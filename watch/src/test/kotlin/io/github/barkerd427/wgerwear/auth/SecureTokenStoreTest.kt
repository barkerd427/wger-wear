package io.github.barkerd427.wgerwear.auth

import androidx.datastore.core.DataStore
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import io.github.barkerd427.wgerwear.core.auth.TokenStorageBusy
import io.github.barkerd427.wgerwear.core.auth.Tokens
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric has no AndroidKeyStore provider, so the AEAD here is an in-memory Tink keyset; the
 * production keystore-wrapped keyset is built by [SecureTokenStore.create] (checked on the emulator).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SecureTokenStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val aead: Aead by lazy {
        AeadConfig.register()
        KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM).getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun <T> withStore(file: File, test: suspend (SecureTokenStore, DataStore<ByteArray>) -> T): T {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val ds = SecureTokenStore.dataStore(file, scope)
            return runBlocking { test(SecureTokenStore(ds, aead), ds) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun roundTripAndClear() {
        val file = File(context.filesDir, "tokens-test-${System.nanoTime()}.bin")
        val t = Tokens("at-secret-123", "rt-secret-456", Instant.parse("2026-11-01T11:00:00Z"), setOf("openid", "api:read"))
        withStore(file) { store, _ ->
            assertNull(store.load())
            store.save(t)
            assertEquals(t, store.load())
            store.save(t.copy(needsSignIn = true))
            assertTrue(store.load()!!.needsSignIn)
            store.save(t)
        }
        // Encrypted at rest: neither token appears in the file.
        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertTrue(raw.isNotEmpty())
        assertFalse("at-secret-123" in raw || "rt-secret-456" in raw)
        // A new process (new DataStore) reads it back, then clear() removes it.
        withStore(file) { store, _ ->
            assertEquals(t, store.load())
            store.clear()
            assertNull(store.load())
        }
        withStore(file) { store, _ -> assertNull(store.load()) }
    }

    @Test
    fun undecryptableBlobLoadsAsSignedOut() {
        val file = File(context.filesDir, "tokens-test-${System.nanoTime()}.bin")
        file.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30))
        withStore(file) { store, _ -> assertNull(store.load()) }
    }

    @Test
    fun keystoreUnavailableIsBusyNotSignedOut() {
        // Robolectric has no AndroidKeyStore: unconfirmed failure -> busy, nothing wiped or written.
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = SecureTokenStore.create(context, scope, "robo_tokens")
            runBlocking {
                try {
                    store.load()
                    org.junit.Assert.fail("expected TokenStorageBusy")
                } catch (_: TokenStorageBusy) {
                }
                try {
                    store.save(Tokens("at-x", "rt-x", Instant.EPOCH, emptySet()))
                    org.junit.Assert.fail("expected TokenStorageBusy")
                } catch (_: TokenStorageBusy) {
                }
            }
            assertFalse(store.writable)
            assertFalse(SecureTokenStore.tokenFile(context, "robo_tokens").exists())
        } finally {
            scope.cancel()
        }
    }
}
