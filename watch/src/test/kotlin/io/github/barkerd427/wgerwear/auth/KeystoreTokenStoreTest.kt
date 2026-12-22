package io.github.barkerd427.wgerwear.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import io.github.barkerd427.wgerwear.core.auth.TokenStorageBusy
import io.github.barkerd427.wgerwear.core.auth.TokenStorageUnavailable
import io.github.barkerd427.wgerwear.core.auth.Tokens
import java.io.File
import java.security.GeneralSecurityException
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review R1: only a confirmed Keystore/keyset failure may wipe; anything else is "busy, retry later". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class KeystoreTokenStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val aead: Aead by lazy {
        AeadConfig.register()
        KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM).getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }
    private val tokens = Tokens("at-secret", "rt-secret", Instant.parse("2026-11-01T11:00:00Z"), setOf("openid"), subject = "7")

    /** Fails [failures] opens, then works; reports [diagnosis]; [wipe] deletes the token file. */
    private inner class FakeAccess(val file: File, var failures: Int, var diagnosis: KeystoreDiagnosis, var failAfterWipe: Boolean = false) : KeystoreAccess {
        var opens = 0
        var wipes = 0
        override fun open(): Aead {
            opens++
            if (failures > 0) {
                failures--
                throw GeneralSecurityException("keystore says no")
            }
            if (failAfterWipe && wipes > 0) throw GeneralSecurityException("still no")
            return aead
        }
        override fun diagnose() = diagnosis
        override fun wipe() {
            wipes++
            file.delete()
        }
    }

    private fun <T> withScope(block: suspend (CoroutineScope) -> T): T {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            return runBlocking { block(scope) }
        } finally {
            scope.cancel()
        }
    }

    private fun fileWithTokens(): File {
        val file = File(context.filesDir, "ks-test-${System.nanoTime()}.bin")
        withScope { scope -> SecureTokenStore(SecureTokenStore.dataStore(file, scope), aead).save(tokens) }
        return file
    }

    @Test
    fun keystoreFailureWithKeyPresentKeepsTheTokenFile() {
        val file = fileWithTokens()
        val before = file.readBytes()
        val access = FakeAccess(file, failures = 100, diagnosis = KeystoreDiagnosis.UNCONFIRMED)
        val sleeps = mutableListOf<Long>()
        withScope { scope ->
            val store = KeystoreTokenStore(access, sleep = { sleeps += it }) { SecureTokenStore.dataStore(file, scope) }
            try {
                store.load()
                fail("expected TokenStorageBusy")
            } catch (_: TokenStorageBusy) {
            }
            assertEquals(listOf(250L, 1_000L), sleeps)
            assertEquals(3, access.opens) // retried with backoff, then diagnosed
            assertEquals(0, access.wipes)
            assertFalse(store.writable)
            try {
                store.save(tokens.copy(access = "other"))
                fail("expected TokenStorageBusy")
            } catch (_: TokenStorageBusy) {
            }
            assertArrayEquals(before, file.readBytes())
            assertEquals(0, access.wipes)
            access.failures = 0
            // The Keystore answers again: the same store now reads the kept sign-in.
            assertEquals(tokens, store.load())
            assertTrue(store.writable)
        }
    }

    @Test
    fun confirmedCorruptKeysetRecoversSignedOut() {
        val file = fileWithTokens()
        val access = FakeAccess(file, failures = 3, diagnosis = KeystoreDiagnosis.CONFIRMED_BROKEN)
        withScope { scope ->
            val store = KeystoreTokenStore(access, sleep = {}) { SecureTokenStore.dataStore(file, scope) }
            assertNull(store.load())
            assertEquals(1, access.wipes)
            assertTrue(store.writable)
            store.save(tokens)
            assertEquals(tokens, store.load())
        }
    }

    @Test
    fun confirmedFailureThatCannotBeRebuiltIsUnavailable() {
        val file = fileWithTokens()
        val access = FakeAccess(file, failures = 3, diagnosis = KeystoreDiagnosis.CONFIRMED_BROKEN, failAfterWipe = true)
        withScope { scope ->
            val store = KeystoreTokenStore(access, sleep = {}) { SecureTokenStore.dataStore(file, scope) }
            assertNull(store.load())
            assertFalse(store.writable)
            try {
                store.save(tokens)
                fail("expected TokenStorageUnavailable")
            } catch (_: TokenStorageUnavailable) {
            }
            store.clear()
        }
    }

    @Test
    fun userResetOfAStuckStoreWipesAndReopens() {
        val file = fileWithTokens()
        val access = FakeAccess(file, failures = 1_000, diagnosis = KeystoreDiagnosis.UNCONFIRMED)
        withScope { scope ->
            val store = KeystoreTokenStore(access, sleep = {}) { SecureTokenStore.dataStore(file, scope) }
            try {
                store.load()
                fail("expected TokenStorageBusy")
            } catch (_: TokenStorageBusy) {
            }
            assertEquals(0, access.wipes)
            access.failures = 0 // the wiped Keystore entry can be recreated
            store.reset()
            assertEquals(1, access.wipes)
            assertFalse(file.exists())
            assertNull(store.load())
            store.save(tokens)
            assertEquals(tokens, store.load())
        }
    }
}
