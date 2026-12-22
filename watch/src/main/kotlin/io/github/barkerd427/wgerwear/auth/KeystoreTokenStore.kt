package io.github.barkerd427.wgerwear.auth

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import androidx.datastore.core.DataStore
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.integration.android.AndroidKeystoreKmsClient
import com.google.crypto.tink.subtle.Hex
import io.github.barkerd427.wgerwear.core.auth.TokenStorageBusy
import io.github.barkerd427.wgerwear.core.auth.TokenStorageUnavailable
import io.github.barkerd427.wgerwear.core.auth.TokenStore
import io.github.barkerd427.wgerwear.core.auth.Tokens
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.BadPaddingException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Whether a failure to open the keyset is proven to be permanent (so wiping loses nothing readable). */
enum class KeystoreDiagnosis {
    /** The Keystore answers and the master key is gone, or it works and the stored keyset will not decrypt. */
    CONFIRMED_BROKEN,

    /** Anything else (Keystore not answering, master key present but failing): may be transient. */
    UNCONFIRMED,
}

/** The Keystore operations [KeystoreTokenStore] needs; tests inject failures. */
interface KeystoreAccess {
    /** The Keystore-wrapped AEAD; throws on any failure. */
    fun open(): Aead
    fun diagnose(): KeystoreDiagnosis
    /** Deletes the keyset prefs, the token file and the Keystore aliases. */
    fun wipe()
}

/**
 * Opens the Keystore lazily and decides what a failure means (review R1).
 *
 * - Opening is retried with a short backoff ([backoffMs], default 250 ms then 1 s).
 * - Still failing: [KeystoreAccess.diagnose]. Only a CONFIRMED failure wipes the store and rebuilds it
 *   (signed out); if even that fails the store is permanently unusable for this process (`load()`
 *   null, `save()` throws [TokenStorageUnavailable], [writable] false).
 * - An UNCONFIRMED failure wipes nothing: `load()`, `save()` and `clear()` throw [TokenStorageBusy],
 *   so `TokenManager` stays unloaded (not signed out), the sync worker retries later and sign-in is
 *   refused before any account clear. The next call tries to open again.
 */
class KeystoreTokenStore(
    private val access: KeystoreAccess,
    private val backoffMs: List<Long> = listOf(0L, 250L, 1_000L),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val openDataStore: () -> DataStore<ByteArray>,
) : TokenStore {
    private sealed interface State {
        class Ready(val store: SecureTokenStore) : State
        data object Broken : State
    }

    private val lock = Mutex()
    @Volatile private var state: State? = null

    override val writable: Boolean get() = state is State.Ready

    private suspend fun opened(): State? = state ?: lock.withLock {
        state ?: withContext(Dispatchers.IO) { tryOpen() }?.also { state = it }
    }

    private suspend fun tryOpen(): State? {
        var failure: Exception? = null
        for (wait in backoffMs) {
            if (wait > 0) sleep(wait)
            try {
                return ready(access.open())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
        }
        return when (access.diagnose()) {
            KeystoreDiagnosis.UNCONFIRMED -> {
                Log.w(TAG, "secure storage busy (${failure?.javaClass?.simpleName}); keeping the store, retrying later")
                null
            }
            KeystoreDiagnosis.CONFIRMED_BROKEN -> {
                Log.w(TAG, "token keyset confirmed unusable (${failure?.javaClass?.simpleName}); wiping and rebuilding")
                access.wipe()
                try {
                    ready(access.open())
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "secure storage unavailable after a reset (${e.javaClass.simpleName}); staying signed out")
                    State.Broken
                }
            }
        }
    }

    /** The DataStore is created only once the AEAD works (and so after any wipe). */
    private fun ready(aead: Aead) = State.Ready(SecureTokenStore(openDataStore(), aead))

    override suspend fun load(): Tokens? = when (val s = opened()) {
        null -> throw TokenStorageBusy()
        State.Broken -> null
        is State.Ready -> s.store.load()
    }

    override suspend fun save(t: Tokens) = when (val s = opened()) {
        null -> throw TokenStorageBusy()
        State.Broken -> throw TokenStorageUnavailable()
        is State.Ready -> s.store.save(t)
    }

    override suspend fun clear() = when (val s = opened()) {
        null -> throw TokenStorageBusy()
        State.Broken -> Unit
        is State.Ready -> s.store.clear()
    }

    /**
     * The user's "Reset sign-in": wipes keyset, token file and Keystore alias without needing the
     * Keystore to answer, then forgets the open state so the next call builds a fresh store. Only
     * possible before the DataStore was opened (it cannot be reopened in-process after a delete):
     * a Ready store is cleared instead.
     */
    override suspend fun reset() {
        lock.withLock {
            when (val s = state) {
                is State.Ready -> s.store.clear()
                else -> withContext(Dispatchers.IO) {
                    access.wipe()
                    state = null
                }
            }
        }
    }

    private companion object {
        const val TAG = "SecureTokenStore"
    }
}

/** The raw Keystore checks [AndroidKeystoreAccess.diagnose] relies on; tests replace them. */
interface KeystoreProbes {
    /** Encrypt/decrypt round trip with a separate canary key (created when absent); throws unless the Keystore serves. */
    fun canaryRoundTrip()
    /** `containsAlias` for the master key. On keystore2 a busy daemon also answers false (see [AndroidKeystoreAccess]). */
    fun hasMasterAlias(): Boolean
    /** Encrypt/decrypt round trip with the master key; throws when it does not work right now. */
    fun masterRoundTrip()
    /** Decrypts and parses the stored keyset (hex) under the master key; throws on failure. */
    fun parseKeyset(hex: String)
}

/** The real probes against AndroidKeyStore. */
class AndroidKeystoreProbes(name: String) : KeystoreProbes {
    private val masterUri = "android-keystore://${name}_master_key"
    private val canaryUri = "android-keystore://${name}_probe"

    private fun roundTrip(aead: Aead) {
        val probe = "probe".toByteArray()
        check(aead.decrypt(aead.encrypt(probe, ByteArray(0)), ByteArray(0)).contentEquals(probe)) { "round trip mismatch" }
    }

    override fun canaryRoundTrip() = roundTrip(AndroidKeystoreKmsClient.getOrGenerateNewAeadKey(canaryUri))

    override fun hasMasterAlias(): Boolean =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(masterUri.removePrefix("android-keystore://"))

    override fun masterRoundTrip() = roundTrip(AndroidKeystoreKmsClient().getAead(masterUri))

    override fun parseKeyset(hex: String) {
        // A fresh handle each time: a cached one would point at a key a wipe has since replaced.
        TinkProtoKeysetFormat.parseEncryptedKeyset(Hex.decode(hex), AndroidKeystoreKmsClient().getAead(masterUri), ByteArray(0))
    }
}

/** Which boot this is and the time since it; never the wall clock (review C2). Tests replace it. */
interface BootClock {
    /** `Settings.Global.BOOT_COUNT`, or -1 when it cannot be read. */
    fun bootCount(): Int
    /** `SystemClock.elapsedRealtime()`: monotonic within one boot, across process restarts too. */
    fun elapsedRealtime(): Long
}

class AndroidBootClock(private val context: Context) : BootClock {
    override fun bootCount(): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
}

/**
 * The real Keystore + Tink keyset in shared prefs, named after the store.
 *
 * API 36 Keystore facts (AOSP `android/security/keystore2/AndroidKeyStoreSpi.java` and
 * `KeyStore2.java`, Android SDK sources android-36, read 2026-10-26):
 * - `KeyStore.load(null)` only does `KeyStore2.getInstance()`: no daemon call, so it proves nothing.
 * - `containsAlias(a)` is `getKeyMetadata(a) != null`, and `getKeyMetadata` catches every
 *   `android.security.KeyStoreException` (logging codes other than KEY_NOT_FOUND) and returns null.
 *   A busy or restarting daemon (SYSTEM_ERROR, BUSY, a lost binder after one 1 s retry) therefore
 *   reads as "alias missing", not as an error. Only a missing service (`IllegalStateException` from
 *   `getService`) throws.
 *
 * Hence "alias missing" is trusted only after the canary key proved the daemon serves, the alias
 * was re-checked after a second canary round trip, and the same answer came back in an earlier
 * diagnosis of the same boot between [missingConfirmMs] and [missingWindowMs] before (review C2).
 * The first sighting is stored in plain prefs as (BOOT_COUNT, elapsedRealtime), so it spans process
 * restarts but not reboots (boot is exactly when the Keystore flakes), and wall-clock jumps (NTP or
 * phone time sync after a stale RTC) cannot age it. A sighting from another boot, older than the
 * window or "from the future" is replaced by the current one; an unreadable boot count never
 * confirms. Tink's `build()` is never called while a keyset exists and the alias reads as missing
 * (it would mint a new master key over the alias).
 */
class AndroidKeystoreAccess(
    private val context: Context,
    private val name: String,
    private val probes: KeystoreProbes = AndroidKeystoreProbes(name),
    private val bootClock: BootClock = AndroidBootClock(context),
    private val missingConfirmMs: Long = 60_000L,
    private val missingWindowMs: Long = 30 * 60_000L,
) : KeystoreAccess {
    private val prefsName = "${name}_keyset_prefs"
    private val keysetName = "${name}_keyset"
    private val alias = "${name}_master_key"
    private val masterUri = "android-keystore://$alias"
    private val canaryAlias = "${name}_probe"
    private val statePrefs get() = context.getSharedPreferences("${name}_keystore_state", Context.MODE_PRIVATE)

    /**
     * Builds the keyset under the Keystore master key. Refuses Tink's cleartext fallback (no Keystore),
     * a keyset stored in clear although the master key works, and (before calling Tink) a keyset whose
     * master alias reads as missing.
     */
    override fun open(): Aead {
        if (storedKeysetHex() != null && !probes.hasMasterAlias()) {
            throw GeneralSecurityException("master key alias reads as missing; not letting Tink mint a new one")
        }
        AeadConfig.register()
        val manager = AndroidKeysetManager.Builder()
            .withSharedPref(context, keysetName, prefsName)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(masterUri)
            .build()
        if (!manager.isUsingKeystore) throw GeneralSecurityException("Android Keystore unavailable; refusing a cleartext keyset")
        // Tink silently accepts a cleartext keyset when decryption fails; insist it is encrypted.
        storedKeysetHex()?.let(probes::parseKeyset)
        clearSuspect()
        return manager.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun storedKeysetHex(): String? =
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).getString(keysetName, null)

    // commit = true: the sighting must be on disk before the process can die (it spans restarts).
    private fun clearSuspect() = statePrefs.edit(commit = true) {
        remove(KEY_MISSING_BOOT)
        remove(KEY_MISSING_ELAPSED)
        remove(LEGACY_KEY_MISSING_SINCE)
    }

    /**
     * Whether this "missing" answer repeats a sighting from the same boot 60 s to 30 min earlier. When it
     * does not, this one becomes the sighting, except while one from this boot is under a minute old
     * (the retries keep the first so they can confirm it a minute later).
     */
    private fun repeatsEarlierSighting(): Boolean {
        val boot = bootClock.bootCount()
        val now = bootClock.elapsedRealtime()
        val prefs = statePrefs
        val firstBoot = prefs.getInt(KEY_MISSING_BOOT, -1)
        val first = prefs.getLong(KEY_MISSING_ELAPSED, -1L)
        if (boot >= 0 && firstBoot == boot && first >= 0) {
            val delta = now - first
            if (delta in missingConfirmMs..missingWindowMs) return true
            if (delta in 0 until missingConfirmMs) return false
        }
        prefs.edit(commit = true) {
            putInt(KEY_MISSING_BOOT, boot)
            putLong(KEY_MISSING_ELAPSED, now)
            remove(LEGACY_KEY_MISSING_SINCE)
        }
        return false
    }

    override fun diagnose(): KeystoreDiagnosis {
        val keyset = storedKeysetHex()
        if (keyset == null && !SecureTokenStore.tokenFile(context, name).exists()) {
            return KeystoreDiagnosis.UNCONFIRMED // nothing stored: no reason to wipe, retry instead
        }
        if (!attempt { probes.canaryRoundTrip() }) return KeystoreDiagnosis.UNCONFIRMED
        val present = check { probes.hasMasterAlias() } ?: return KeystoreDiagnosis.UNCONFIRMED
        if (!present) {
            // Re-check after proving the daemon serves once more.
            if (!attempt { probes.canaryRoundTrip() }) return KeystoreDiagnosis.UNCONFIRMED
            val again = check { probes.hasMasterAlias() } ?: return KeystoreDiagnosis.UNCONFIRMED
            if (!again) {
                return if (repeatsEarlierSighting()) KeystoreDiagnosis.CONFIRMED_BROKEN else KeystoreDiagnosis.UNCONFIRMED
            }
        }
        clearSuspect()
        if (keyset == null) return KeystoreDiagnosis.UNCONFIRMED
        if (!attempt { probes.masterRoundTrip() }) return KeystoreDiagnosis.UNCONFIRMED
        val failure = try {
            probes.parseKeyset(keyset)
            return KeystoreDiagnosis.UNCONFIRMED // the keyset is fine: the failure was not about it
        } catch (e: Exception) {
            e
        }
        // Only a real tag or parse failure counts, and only if the master key still works afterwards.
        if (!isConfirmedKeysetFailure(failure)) return KeystoreDiagnosis.UNCONFIRMED
        return if (attempt { probes.masterRoundTrip() }) KeystoreDiagnosis.CONFIRMED_BROKEN else KeystoreDiagnosis.UNCONFIRMED
    }

    private inline fun attempt(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (_: Exception) {
        false
    }

    private inline fun check(block: () -> Boolean): Boolean? = try {
        block()
    } catch (_: Exception) {
        null
    }

    override fun wipe() {
        runCatching { context.deleteSharedPreferences(prefsName) }
        runCatching { SecureTokenStore.tokenFile(context, name).delete() }
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
        // The canary holds nothing secret and is recreated on demand; leave no alias behind.
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(canaryAlias) }
        runCatching { clearSuspect() }
    }

    companion object {
        private const val KEY_MISSING_BOOT = "master_missing_boot_count"
        private const val KEY_MISSING_ELAPSED = "master_missing_elapsed_ms"
        /** Round 3's wall-clock sighting: ignored and removed. */
        private const val LEGACY_KEY_MISSING_SINCE = "master_missing_since_ms"

        /**
         * Deterministic keyset failures (Tink 1.23): the master AEAD rejected the ciphertext
         * ([BadPaddingException], incl. AEADBadTagException; Tink does not retry these), the encrypted
         * keyset is not a valid proto ("Parse keyset failed"), the decrypted bytes are not a keyset
         * ("invalid keyset, corrupted key material"), or the stored value is not hex. Anything else
         * (ProviderException, java.security.KeyStoreException, other errors) may be the Keystore.
         */
        fun isConfirmedKeysetFailure(e: Throwable): Boolean = when {
            e is BadPaddingException || e.cause is BadPaddingException -> true
            e is IllegalArgumentException -> true // Hex.decode: not a hex string
            e is java.security.KeyStoreException -> false
            e is GeneralSecurityException ->
                e.message == "Parse keyset failed" || e.message?.startsWith("invalid keyset") == true
            else -> false
        }
    }
}
