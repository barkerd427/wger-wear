package io.github.barkerd427.wgerwear.core.auth

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.github.barkerd427.wgerwear.core.sync.MutableClock
import io.github.barkerd427.wgerwear.core.sync.SignInRequiredException
import io.github.barkerd427.wgerwear.core.sync.TokenGate
import io.github.barkerd427.wgerwear.core.sync.wgerWatchSchema
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Persists like the real store: the last saved value, readable by a new manager after a "crash". */
internal class MemoryStore(var saved: Tokens? = null) : TokenStore {
    var saves = 0
    var failNextSave: Throwable? = null
    /** The next N loads throw [TokenStorageBusy] (Keystore not ready). */
    var loadFailures = 0
    var writableFlag = true
    override val writable: Boolean get() = writableFlag

    override suspend fun load(): Tokens? {
        if (loadFailures > 0) {
            loadFailures--
            throw TokenStorageBusy()
        }
        return saved
    }

    override suspend fun save(t: Tokens) {
        failNextSave?.let { failNextSave = null; throw it }
        saves++
        saved = t
    }

    override suspend fun clear() {
        saved = null
    }

    var resets = 0
    override suspend fun reset() {
        resets++
        saved = null
    }
}

class TokenManagerTest {
    private val t0 = Instant.parse("2026-11-01T10:00:00Z")
    private val json = headersOf("Content-Type", "application/json")

    /** Fake token endpoint: hands out at-N/rt-N (rotating) unless [revoked]. */
    private inner class Idp {
        val refreshes = AtomicInteger()
        val refreshTokensSeen = mutableListOf<String>()
        var revoked = false
        var down = false
        /** Overrides the token answer (status, body, content type). */
        var override: Triple<HttpStatusCode, String, Boolean>? = null
        var delayMs = 0L
        val revokes = mutableListOf<String>()
        val revokeHints = mutableListOf<String>()
        val revokeFailsFor = mutableSetOf<String>()
        val engine = MockEngine { req ->
            val form = parseQueryString(String(req.body.toByteArray())).entries().associate { it.key to it.value.single() }
            when (req.url.encodedPath) {
                "/identity/o/api/token" -> {
                    if (delayMs > 0) delay(delayMs)
                    refreshTokensSeen += form.getValue("refresh_token")
                    when {
                        override != null -> override!!.let { (st, body, isJson) ->
                            if (isJson) respond(body, st, json) else respond(body, st, headersOf("Content-Type", "text/html"))
                        }
                        down -> respond("bad gateway", HttpStatusCode.BadGateway)
                        revoked -> respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest, json)
                        else -> {
                            val n = refreshes.incrementAndGet() + 1
                            respond(
                                """{"access_token":"at-$n","token_type":"Bearer","expires_in":3600,"scope":"openid profile api:read api:write","refresh_token":"rt-$n"}""",
                                HttpStatusCode.OK, json,
                            )
                        }
                    }
                }
                "/identity/o/api/userinfo" -> respond("""{"sub":"1"}""", HttpStatusCode.OK, json)
                "/identity/o/api/revoke" -> {
                    revokes += form.getValue("token")
                    revokeHints += form.getValue("token_type_hint")
                    if (form.getValue("token") in revokeFailsFor) respond("down", HttpStatusCode.BadGateway) else respond("", HttpStatusCode.OK)
                }
                else -> error("unexpected ${req.url}")
            }
        }
    }

    private fun tokens(n: Int = 1, expiresAt: Instant = t0.plusSeconds(3600)) =
        Tokens("at-$n", "rt-$n", expiresAt, Oidc.SCOPES)

    /** The fake monotonic clock ([ElapsedClock]) handed to the rig's TokenManager. */
    private var elapsedMs = 0L

    private fun rig(
        stored: Tokens? = tokens(),
        test: suspend CoroutineScope.(Idp, MemoryStore, MutableClock, TokenManager) -> Unit,
    ) = runBlocking {
        val idp = Idp()
        val store = MemoryStore(stored)
        val clock = MutableClock(t0)
        val tm = TokenManager(Oidc(HttpClient(idp.engine), "http://wger.test", "wger-wear", clock), store, clock, this, elapsed = ElapsedClock { elapsedMs })
        test(idp, store, clock, tm)
    }

    @Test
    fun refreshKeepsTheAccountSubject() = rig(stored = tokens(expiresAt = t0).copy(subject = "42")) { _, store, _, tm ->
        assertEquals("at-2", tm.get())
        assertEquals("42", store.saved!!.subject)
    }

    @Test
    fun refreshesSixtySecondsEarly() = rig(stored = tokens(expiresAt = t0.plusSeconds(61))) { idp, store, clock, tm ->
        assertEquals("at-1", tm.accessToken())
        assertEquals(0, idp.refreshes.get())
        clock.now = t0.plusSeconds(1) // exactly 60 s before expiry
        assertEquals("at-2", tm.accessToken())
        assertEquals(1, idp.refreshes.get())
        assertEquals(listOf("rt-1"), idp.refreshTokensSeen)
        assertEquals("rt-2", store.saved!!.refresh)
        assertEquals("at-2", tm.get()) // fresh again: no second refresh
        assertEquals(1, idp.refreshes.get())
        assertEquals(AuthState.SignedIn, tm.state.value)
    }

    @Test
    fun concurrentCallersRefreshOnce() = rig(stored = tokens(expiresAt = t0)) { idp, _, _, tm ->
        idp.delayMs = 50
        val got = (1..10).map { async { tm.accessToken() } }.awaitAll()
        assertEquals(List(10) { "at-2" }, got)
        assertEquals(1, idp.refreshes.get())

        // Ten concurrent 401s on the same token (ten gates, ten queues) -> one refresh.
        val forced = (1..10).map { async { tm.forceRefresh(rejected = "at-2") } }.awaitAll()
        assertEquals(List(10) { "at-3" }, forced)
        assertEquals(2, idp.refreshes.get())

        // Plain forceRefresh() callers racing each other also share one refresh.
        val plain = (1..10).map { async { tm.forceRefresh() } }.awaitAll()
        assertEquals(List(10) { "at-4" }, plain)
        assertEquals(3, idp.refreshes.get())
    }

    @Test
    fun newPairSavedBeforeAccessReturned() = rig(stored = tokens(expiresAt = t0)) { idp, store, clock, tm ->
        // The save fails (process dies) after the server already rotated rt-1 -> rt-2: no access token
        // may be handed out while only the old, rotated refresh token is stored.
        store.failNextSave = IllegalStateException("crash")
        try {
            tm.accessToken()
            fail("expected the failed save to surface")
        } catch (_: IllegalStateException) {
        }
        assertEquals("rt-1", store.saved!!.refresh)
        // Next call persists the pair it holds before handing anything out (no second refresh).
        assertEquals("at-2", tm.accessToken())
        assertEquals("rt-2", store.saved!!.refresh)
        assertEquals(1, idp.refreshes.get())

        // Crash after the save: a new process reloads the new pair and uses it without refreshing.
        val reborn = TokenManager(Oidc(HttpClient(idp.engine), "http://wger.test", "wger-wear", clock), store, clock, this)
        assertEquals("at-2", reborn.accessToken())
        assertEquals(1, idp.refreshes.get())
        assertEquals(AuthState.SignedIn, reborn.state.value)
    }

    @Test
    fun revokedMovesToNeedsSignInWithoutTouchingQueue() = rig(stored = tokens(expiresAt = t0)) { idp, store, clock, tm ->
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        try {
            db.execute(
                "INSERT INTO hr_buffer (id, session_id, kind, t, bpm, external_id, status) VALUES ('h1', NULL, 'workout', 1, 80, 'e1', 'pending')",
            )
            db.execute("INSERT INTO manager_workoutsession (id, routine_id, day_id, impression) VALUES ('s1', 7, 21, '2')")
            idp.revoked = true
            try {
                tm.accessToken()
                fail("expected NeedsSignInException")
            } catch (_: NeedsSignInException) {
            }
            assertEquals(AuthState.NeedsSignIn, tm.state.value)
            // No loop: later calls throw without another refresh.
            repeat(3) {
                try {
                    tm.get()
                    fail("expected NeedsSignInException")
                } catch (e: SignInRequiredException) {
                    assertTrue(e is NeedsSignInException)
                }
            }
            assertEquals(1, idp.refreshTokensSeen.size)
            assertEquals(1L, db.get("SELECT count(*) FROM hr_buffer") { it.getLong(0)!! })
            assertEquals(1, db.getCrudBatch()!!.crud.size)
            // The pause survives a restart: no refresh attempt from a new process either.
            val reborn = TokenManager(Oidc(HttpClient(idp.engine), "http://wger.test", "wger-wear", clock), store, clock, this)
            reborn.load()
            assertEquals(AuthState.NeedsSignIn, reborn.state.value)
            assertEquals(1, idp.refreshTokensSeen.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun transientRefreshFailureKeepsSignedIn() = rig(stored = tokens(expiresAt = t0)) { idp, _, _, tm ->
        idp.down = true
        try {
            tm.accessToken()
            fail("expected IOException")
        } catch (e: java.io.IOException) {
            assertFalse(e is SignInRequiredException)
        }
        assertEquals(AuthState.SignedIn, tm.state.value)
        idp.down = false
        assertEquals("at-2", tm.accessToken())
    }

    @Test
    fun forceRefreshRefreshesBeforeExpiry() = rig { idp, store, _, tm ->
        assertEquals("at-1", tm.get())
        assertEquals("at-2", tm.forceRefresh())
        assertEquals(1, idp.refreshes.get())
        assertEquals("rt-2", store.saved!!.refresh)
        // A rejected token that is no longer current: someone already refreshed, nothing sent.
        assertEquals("at-2", tm.forceRefresh(rejected = "at-1"))
        assertEquals(1, idp.refreshes.get())
    }

    @Test
    fun needsSignInMovesState() = rig { idp, store, _, tm ->
        // F17: an upload gets 401, refreshes once, gets 401 again -> needsSignIn.
        var uploads = 0
        val api = HttpClient(MockEngine { uploads++; respond("", HttpStatusCode.Unauthorized) })
        val gate = TokenGate(tm)
        try {
            gate.send { token -> api.get("http://wger.test/api/v2/powersync-token") { bearerAuth(token) } }
            fail("expected SignInRequiredException")
        } catch (_: SignInRequiredException) {
        }
        assertEquals(2, uploads)
        assertEquals(1, idp.refreshes.get())
        assertEquals(AuthState.NeedsSignIn, tm.state.value)
        // Paused for every queue: no token, no refresh, no request.
        repeat(2) {
            try {
                TokenGate(tm).send { token -> api.get("http://wger.test/x") { bearerAuth(token) } }
                fail("expected SignInRequiredException")
            } catch (_: SignInRequiredException) {
            }
        }
        assertEquals(2, uploads)
        assertEquals(1, idp.refreshes.get())
        yield()
        tm.awaitPersisted()
        assertTrue(store.saved!!.needsSignIn)

        // Signing in again clears the pause.
        tm.signIn(tokens(9))
        assertEquals(AuthState.SignedIn, tm.state.value)
        assertEquals("at-9", tm.get())
        assertFalse(store.saved!!.needsSignIn)
    }

    @Test
    fun signedOutThrowsAndSignOutRevokesAndClears() = rig(stored = null) { idp, store, _, tm ->
        tm.load()
        assertEquals(AuthState.SignedOut, tm.state.value)
        try {
            tm.get()
            fail("expected NotSignedInException")
        } catch (_: NotSignedInException) {
        }
        tm.signIn(tokens(5))
        assertEquals("at-5", tm.get())
        tm.signOut()
        assertEquals(AuthState.SignedOut, tm.state.value)
        assertEquals(null, store.saved)
        assertEquals("W-10: the refresh token, then the access token", listOf("rt-5", "at-5"), idp.revokes)
        assertEquals(listOf("refresh_token", "access_token"), idp.revokeHints)
        assertEquals(0, idp.refreshes.get())
    }

    /** W-10: a failed refresh revoke still revokes the access token; sign-out is local either way. */
    @Test
    fun signOutRevokesTheAccessTokenEvenWhenTheRefreshRevokeFails() = rig(stored = tokens(5)) { idp, store, _, tm ->
        tm.load()
        idp.revokeFailsFor += "rt-5"
        tm.signOut()
        assertEquals(AuthState.SignedOut, tm.state.value)
        assertEquals(null, store.saved)
        assertEquals(listOf("rt-5", "at-5"), idp.revokes)
    }

    @Test
    fun nonOAuth4xxOnRefreshIsTransient() = rig(stored = tokens(expiresAt = t0)) { idp, store, _, tm ->
        for ((status, body, isJson) in listOf(
            Triple(HttpStatusCode.RequestTimeout, """{"error":"timeout"}""", true),
            Triple(HttpStatusCode.TooManyRequests, """{"error":"slow down"}""", true),
            Triple(HttpStatusCode.Forbidden, "<html>proxy says no</html>", false),
            Triple(HttpStatusCode.NotFound, """{"detail":"not found"}""", true),
        )) {
            idp.override = Triple(status, body, isJson)
            try {
                tm.get()
                fail("expected IOException for $status")
            } catch (e: java.io.IOException) {
                assertFalse("$status must not pause", e is SignInRequiredException)
            }
            assertEquals(AuthState.SignedIn, tm.state.value)
            assertFalse(store.saved!!.needsSignIn)
        }
        // A real OAuth refusal still pauses.
        idp.override = Triple(HttpStatusCode.BadRequest, """{"error":"invalid_client"}""", true)
        try {
            tm.get()
            fail("expected NeedsSignInException")
        } catch (_: NeedsSignInException) {
        }
        assertTrue(store.saved!!.needsSignIn)
    }

    @Test
    fun staleNeedsSignInWriteDoesNotRePauseAFreshSignIn() = rig { _, store, _, tm ->
        tm.load()
        tm.needsSignIn() // launches the background write; it has not run yet (single-threaded runBlocking)
        tm.signIn(tokens(9).copy(subject = "1"))
        tm.awaitPersisted()
        assertEquals(AuthState.SignedIn, tm.state.value)
        assertFalse(store.saved!!.needsSignIn)
        assertEquals("at-9", tm.get())
    }

    @Test
    fun failedSaveAfterAccountClearSignsOut() = rig(stored = tokens(1).copy(subject = "1")) { _, store, _, tm ->
        var cleared = false
        store.failNextSave = java.io.IOException("disk full")
        try {
            tm.signIn(tokens(2).copy(subject = "2")) { cleared = true }
            fail("expected the save failure")
        } catch (_: java.io.IOException) {
        }
        assertTrue(cleared)
        // Not left signed in as the old account over its cleared data.
        assertEquals(AuthState.SignedOut, tm.state.value)
        assertEquals(null, store.saved)
        try {
            tm.get()
            fail("expected NotSignedInException")
        } catch (_: NotSignedInException) {
        }
    }

    @Test
    fun failedSaveOnSameAccountKeepsOldSignIn() = rig(stored = tokens(1).copy(subject = "1")) { _, store, _, tm ->
        store.failNextSave = java.io.IOException("disk full")
        try {
            tm.signIn(tokens(2).copy(subject = "1"))
            fail("expected the save failure")
        } catch (_: java.io.IOException) {
        }
        assertEquals(AuthState.SignedIn, tm.state.value)
        assertEquals("at-1", tm.get())
    }

    @Test
    fun busyStoreIsNeitherLoadedNorSignedOut() = rig { idp, store, _, tm ->
        store.loadFailures = 3
        try {
            tm.load()
            fail("expected TokenStorageBusy")
        } catch (_: TokenStorageBusy) {
        }
        assertFalse(tm.ready.value)
        try {
            tm.get()
            fail("expected TokenStorageBusy, not a sign-out")
        } catch (e: TokenStorageBusy) {
            assertFalse(e is SignInRequiredException)
        }
        // Sign-in is refused before any account clear while the store cannot be read.
        var cleared = false
        try {
            tm.signIn(tokens(9).copy(subject = "2")) { cleared = true }
            fail("expected TokenStorageBusy")
        } catch (_: TokenStorageBusy) {
        }
        assertFalse(cleared)
        assertEquals("rt-1", store.saved!!.refresh)
        // Readable again: the stored sign-in is still there.
        assertEquals("at-1", tm.get())
        assertTrue(tm.ready.value)
        assertEquals(AuthState.SignedIn, tm.state.value)
        assertEquals(0, idp.refreshes.get())
    }

    @Test
    fun unwritableStoreRefusesSignInBeforeTheClear() = rig(stored = null) { _, store, _, tm ->
        store.writableFlag = false
        var cleared = false
        try {
            tm.signIn(tokens(9).copy(subject = "2")) { cleared = true }
            fail("expected TokenStorageUnavailable")
        } catch (_: TokenStorageUnavailable) {
        }
        assertFalse(cleared)
        assertEquals(AuthState.SignedOut, tm.state.value)
    }

    @Test
    fun staleRejectionOfAnOldTokenIsIgnored() = rig { _, store, _, tm ->
        assertEquals("at-1", tm.get())
        tm.signIn(tokens(9).copy(subject = "1"))
        tm.needsSignIn(rejected = "at-1") // a late second 401 for the previous token
        tm.awaitPersisted()
        assertEquals(AuthState.SignedIn, tm.state.value)
        assertFalse(store.saved!!.needsSignIn)
        assertEquals("at-9", tm.get())
        tm.needsSignIn(rejected = "at-9")
        assertEquals(AuthState.NeedsSignIn, tm.state.value)
        tm.awaitPersisted()
        assertTrue(store.saved!!.needsSignIn)
    }

    @Test
    fun busyStorageIsReportedAndCounted() = rig { _, store, clock, tm ->
        store.loadFailures = 2
        assertEquals(StorageStatus(), tm.storage.value)
        elapsedMs = 5_000
        runCatching { tm.load() }
        clock.now = t0.plusSeconds(30)
        elapsedMs = 35_000
        runCatching { tm.load() }
        assertEquals(StorageStatus(busy = true, failures = 2, sinceElapsedMs = 5_000), tm.storage.value)
        tm.load()
        assertEquals(StorageStatus(), tm.storage.value)
        assertTrue(tm.ready.value)
    }

    /** Task 8 carry-over: the reset offer's 5 minutes are measured on the elapsed clock, never the wall clock. */
    @Test
    fun busySinceComesFromTheElapsedClockNotTheWallClock() = rig { _, store, clock, tm ->
        store.loadFailures = 2
        elapsedMs = 1_000
        runCatching { tm.load() }
        clock.now = t0.minusSeconds(3_600) // the wall clock is set back an hour (NTP, user, time zone)
        elapsedMs = 2_000
        runCatching { tm.load() }
        assertEquals(1_000L, tm.storage.value.sinceElapsedMs)
    }

    @Test
    fun resetStorageForgetsTheStoreAndSignsOut() = rig { _, store, _, tm ->
        store.loadFailures = 100 // stuck busy
        runCatching { tm.load() }
        assertTrue(tm.storage.value.busy)
        store.loadFailures = 0 // the reset rebuilt the storage
        tm.resetStorage()
        assertEquals(1, store.resets)
        assertNull(store.saved)
        assertEquals(AuthState.SignedOut, tm.state.value)
        assertTrue(tm.ready.value)
        assertFalse(tm.storage.value.busy)
        try {
            tm.get()
            fail("expected NotSignedInException")
        } catch (_: NotSignedInException) {
        }
    }
}
