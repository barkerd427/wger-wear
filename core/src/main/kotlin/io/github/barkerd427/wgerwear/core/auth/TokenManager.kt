package io.github.barkerd427.wgerwear.core.auth

import io.github.barkerd427.wgerwear.core.sync.AccessTokens
import io.github.barkerd427.wgerwear.core.sync.SignInRequiredException
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Where the token pair lives (`SecureTokenStore` on the watch). `save` must replace the pair atomically.
 * [load] returns null only when there really is no readable sign-in; a store that cannot be read right
 * now (Keystore not ready) throws [TokenStorageBusy] instead.
 */
interface TokenStore {
    suspend fun load(): Tokens?
    suspend fun save(t: Tokens)
    suspend fun clear()

    /** False when [save] can never succeed (no usable secure storage): sign-in is refused up front. */
    val writable: Boolean get() = true

    /**
     * User-confirmed reset of a store that stays unreadable: forget everything it holds, including
     * its keys, so a fresh one can be built. Default: [clear].
     */
    suspend fun reset() = clear()
}

/**
 * Whether the token store could be read. [failures] counts consecutive failed reads and
 * [sinceElapsedMs] is when the first of them happened on the elapsed clock ([ElapsedClock], Android
 * `SystemClock.elapsedRealtime`), so the UI can offer a user-confirmed reset after a while. Never the
 * wall clock: setting the clock must not bring the reset offer forward (Task 8 carry-over).
 */
data class StorageStatus(val busy: Boolean = false, val failures: Int = 0, val sinceElapsedMs: Long? = null)

/** The store cannot be read or written right now; retry later. Never means "signed out". */
class TokenStorageBusy(cause: Throwable? = null) : IOException("secure storage busy") {
    init {
        cause?.let(::initCause)
    }
}

/** The store can never hold tokens on this device (secure storage unusable after a confirmed reset). */
class TokenStorageUnavailable : IOException("secure storage unavailable")

enum class AuthState { SignedOut, SignedIn, NeedsSignIn }

/** No tokens: the user never signed in, or signed out. */
class NotSignedInException : SignInRequiredException("not signed in to wger")

/** F17 pause: the server refused a fresh token or the refresh token; only a new sign-in clears it. */
class NeedsSignInException(cause: Throwable? = null) : SignInRequiredException("wger sign-in needed") {
    init {
        cause?.let(::initCause)
    }
}

/**
 * The app's [AccessTokens] (F17, M5).
 *
 * - [get] / [accessToken]: the stored access token, refreshed when it expires within [early] (60 s).
 * - Single flight: every refresh runs under one [Mutex] and re-checks after acquiring it, so ten
 *   callers with an expiring token, or ten queues with a 401 on the same token
 *   ([forceRefresh] with `rejected`), cause one refresh request.
 * - Rotation safety: the new pair is written to [store] (one atomic replace) before any caller gets
 *   the new access token. If that write fails, nothing is handed out; the pair stays in memory and the
 *   next call writes it first. A crash after the server rotated but before the write cannot be helped
 *   (the old refresh token is then dead) and ends in [AuthState.NeedsSignIn], never in a loop.
 * - Refusals: `invalid_grant` ([GrantRevoked]) or any other OAuth refusal ([OidcRefused]) on refresh,
 *   or [needsSignIn] from a queue's second 401, move [state] to [AuthState.NeedsSignIn] and persist the
 *   flag. From then on [get] and [forceRefresh] throw [NeedsSignInException] without any request,
 *   also after a restart, until [signIn]. Transient failures (network, 5xx) throw [IOException] and
 *   keep [AuthState.SignedIn]; the next call tries again.
 * - The PowerSync CRUD queue and `hr_buffer` are never touched here; sign-in pauses only stop sending.
 *
 * Tokens are never logged ([Tokens.toString] redacts them).
 */
class TokenManager(
    private val oidc: Oidc,
    private val store: TokenStore,
    private val clock: Clock,
    /** Persists [needsSignIn] (a non-suspending call) in the background. */
    private val scope: CoroutineScope,
    private val early: Duration = Duration.ofSeconds(60),
    /** Measures how long the store has been busy ([StorageStatus.sinceElapsedMs]). */
    private val elapsed: ElapsedClock = ElapsedClock.SYSTEM,
) : AccessTokens {
    private val mutex = Mutex()
    private var loaded = false
    @Volatile private var current: Tokens? = null
    /** [current] differs from what [store] holds; it is written before anything is handed out. */
    private var unsaved = false
    @Volatile private var generation = 0L
    /** Changes only on sign-in and sign-out (not on refresh). */
    @Volatile private var accountGeneration = 0L
    @Volatile private var persistJob: Job? = null

    private val _state = MutableStateFlow(AuthState.SignedOut)
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private val _ready = MutableStateFlow(false)
    /** True once the store has been read, so the UI does not flash "Sign in" at start-up. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** The signed-in account's `sub` (null when signed out or not loaded yet). */
    val subject: String? get() = current?.subject

    private val _storage = MutableStateFlow(StorageStatus())
    /** Busy while the store cannot be read; reset to idle by the first successful read. */
    val storage: StateFlow<StorageStatus> = _storage.asStateFlow()

    /**
     * The user confirmed "Reset sign-in" while the store stayed unreadable: the store forgets
     * everything (keys included), the app is signed out, and the store is read again (which may still
     * throw if the storage stays broken). The caller clears the account's local data.
     */
    suspend fun resetStorage() {
        mutex.withLock {
            store.reset()
            current = null
            unsaved = false
            loaded = false
            generation++
            accountGeneration++
            _state.value = AuthState.SignedOut
            ensureLoaded()
        }
    }

    /** Reads the store once (also done lazily by every call). */
    suspend fun load() {
        mutex.withLock { ensureLoaded() }
    }

    suspend fun accessToken(): String = get()

    override suspend fun get(): String = mutex.withLock {
        val t = usableLocked()
        if (clock.instant().isBefore(t.accessExpiresAt.minus(early))) t.access else refreshLocked(t).access
    }

    override suspend fun forceRefresh(): String {
        val seen = generation
        return mutex.withLock {
            val t = usableLocked()
            if (generation != seen) t.access else refreshLocked(t).access
        }
    }

    override suspend fun forceRefresh(rejected: String): String = mutex.withLock {
        val t = usableLocked()
        if (t.access != rejected) t.access else refreshLocked(t).access
    }

    /**
     * F17 with the refused token: ignored when it is not the current access token (a late second 401
     * for tokens a sign-in has since replaced must not pause the new ones).
     */
    override fun needsSignIn(rejected: String) {
        val cur = current ?: return
        if (cur.access != rejected) {
            log.info("ignoring a sign-in request for a replaced token")
            return
        }
        pause(rejected)
    }

    /** F17: a queue's second 401/403 on a freshly refreshed token. Pauses every queue until [signIn]. */
    override fun needsSignIn() = pause(rejected = null)

    private fun pause(rejected: String?) {
        if (_state.value == AuthState.SignedOut) return
        _state.value = AuthState.NeedsSignIn
        val account = accountGeneration
        // Skipped when a sign-in or sign-out happened before the write got the lock: a stale pause
        // must never land on fresh tokens.
        persistJob = scope.launch {
            mutex.withLock {
                if (accountGeneration == account && (rejected == null || current?.access == rejected)) markNeedsSignInLocked()
            }
        }
    }

    /** Waits for the background write started by [needsSignIn] (tests, and the sync worker before it ends). */
    suspend fun awaitPersisted() {
        persistJob?.join()
    }

    /**
     * A completed sign-in (remote auth, device grant or a debug test token). The account is resolved
     * from userinfo (unless [tokens] already carry it). When it is not the account whose tokens are
     * stored (a different `sub`, or no stored account at all, e.g. after sign-out or an older store),
     * [onAccountChange] clears the previous account's local data first. All of this runs under the
     * token lock, so no queue can obtain a token, and so upload anything, until it is done; only then
     * are the new tokens and subject persisted. A same-account re-sign-in keeps everything. If the
     * account cannot be determined, the sign-in fails and nothing changes.
     */
    suspend fun signIn(tokens: Tokens, onAccountChange: suspend () -> Unit = {}) {
        mutex.withLock {
            ensureLoaded() // throws while the store is busy: nothing below runs, nothing is cleared
            if (!store.writable) throw TokenStorageUnavailable()
            val subject = tokens.subject ?: oidc.subject(tokens.access)
            val previous = current?.subject
            val switching = previous == null || previous != subject
            if (switching) onAccountChange()
            val t = tokens.copy(needsSignIn = false, subject = subject)
            try {
                store.save(t)
            } catch (e: Exception) {
                if (switching) {
                    // The previous account's data is gone: never stay signed in as it over the empty
                    // database. Signed out; the next sign-in clears again (unknown subject).
                    try {
                        store.clear()
                    } catch (c: Exception) {
                        if (c is CancellationException) throw c
                    }
                    current = null
                    unsaved = false
                    generation++
                    accountGeneration++
                    _state.value = AuthState.SignedOut
                    _ready.value = true
                }
                throw e
            }
            accountGeneration++
            current = t
            unsaved = false
            loaded = true
            generation++
            _state.value = AuthState.SignedIn
            _ready.value = true
        }
    }

    /**
     * Forgets the tokens and revokes the grant, then the access token (W-10: it would otherwise stay
     * valid for up to its lifetime whether or not the server cascades the refresh revoke). Each revoke
     * is best effort: an offline watch still signs out locally. The caller clears the local database
     * (`disconnectAndClear()`).
     */
    suspend fun signOut() {
        val old = mutex.withLock {
            ensureLoaded()
            val t = current
            store.clear()
            current = null
            unsaved = false
            generation++
            accountGeneration++
            _state.value = AuthState.SignedOut
            t
        }
        if (old != null) {
            for ((token, hint) in listOf(old.refresh to Oidc.REFRESH_TOKEN, old.access to Oidc.ACCESS_TOKEN)) {
                try {
                    oidc.revoke(token, hint)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.info("sign-out: $hint revoke failed (${e.javaClass.simpleName}); signed out locally")
                }
            }
        }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        // An unreadable store is neither loaded nor signed out: the caller fails (IOException) and the
        // next call reads again. Treating it as signed out would let the next sign-in clear the
        // account's unsent data.
        val t = try {
            store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("token store not readable yet (${e.javaClass.simpleName})")
            _storage.update { StorageStatus(busy = true, failures = it.failures + 1, sinceElapsedMs = it.sinceElapsedMs ?: elapsed.elapsedMs()) }
            throw if (e is IOException) e else TokenStorageBusy(e)
        }
        _storage.value = StorageStatus()
        current = t
        loaded = true
        // A needsSignIn() that raced the first load keeps its pause.
        _state.value = when {
            t == null -> AuthState.SignedOut
            t.needsSignIn || _state.value == AuthState.NeedsSignIn -> AuthState.NeedsSignIn
            else -> AuthState.SignedIn
        }
        _ready.value = true
    }

    /** The current pair, persisted, or a typed sign-in exception. Never sends a request. */
    private suspend fun usableLocked(): Tokens {
        ensureLoaded()
        val t = current ?: throw NotSignedInException()
        if (unsaved) {
            store.save(t) // throws: nothing handed out until the rotated pair is stored
            unsaved = false
        }
        if (t.needsSignIn || _state.value == AuthState.NeedsSignIn) {
            if (!t.needsSignIn) markNeedsSignInLocked()
            throw NeedsSignInException()
        }
        return t
    }

    private suspend fun refreshLocked(old: Tokens): Tokens {
        val refreshed = try {
            oidc.refresh(old.refresh)
        } catch (e: GrantRevoked) {
            markNeedsSignInLocked()
            throw NeedsSignInException(e)
        } catch (e: OidcRefused) {
            markNeedsSignInLocked()
            throw NeedsSignInException(e)
        }
        // Rotation: keep the new pair in memory first (the old refresh token may already be dead), then
        // store it; only after the store accepted it is the access token returned. Same account.
        val fresh = refreshed.copy(subject = old.subject)
        current = fresh
        unsaved = true
        generation++
        store.save(fresh)
        unsaved = false
        return fresh
    }

    private suspend fun markNeedsSignInLocked() {
        val t = current ?: return
        _state.value = AuthState.NeedsSignIn
        if (t.needsSignIn) return
        val marked = t.copy(needsSignIn = true)
        current = marked
        try {
            store.save(marked)
            unsaved = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unsaved = true
            log.warning("could not persist the sign-in pause (${e.javaClass.simpleName})")
        }
    }

    private companion object {
        val log: Logger = Logger.getLogger(TokenManager::class.java.name)
    }
}
