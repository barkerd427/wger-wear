package io.github.barkerd427.wgerwear.auth

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.AuthState
import io.github.barkerd427.wgerwear.core.auth.TokenStorageBusy
import io.github.barkerd427.wgerwear.core.auth.TokenStore
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.home.HomeRoute
import java.io.File
import java.security.KeyStore
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The production store on the emulator's real AndroidKeyStore (review Minor 5) and its recovery from
 * a corrupt keyset or a lost Keystore key (review Important 1). Each test uses its own store name, so
 * the app's own token store is never touched.
 */
@RunWith(AndroidJUnit4::class)
class SecureTokenStoreDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tokens = Tokens("at-device-secret", "rt-device-secret", Instant.parse("2026-11-01T11:00:00Z"), setOf("openid"), subject = "7")

    private fun keystoreHas(alias: String) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)

    private fun prefsFile(name: String) = File(context.applicationInfo.dataDir, "shared_prefs/${name}_keyset_prefs.xml")

    /** Opens the store in its own scope (one DataStore per file per process) and closes it after. */
    private fun <T> withStore(name: String, block: suspend (TokenStore) -> T): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            block(SecureTokenStore.create(context, scope, name))
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
    }

    @Test
    fun keystoreRoundTripAndClear() {
        val name = "itest_roundtrip"
        SecureTokenStore.wipe(context, name)
        withStore(name) { store ->
            assertNull(store.load())
            assertTrue(store.writable)
            store.save(tokens)
            assertEquals(tokens, store.load())
        }
        assertTrue("Keystore master key exists", keystoreHas("${name}_master_key"))
        // A diagnosis creates the canary key; wipe() must remove it with the rest (review nit).
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, AndroidKeystoreAccess(context, name).diagnose())
        assertTrue(keystoreHas("${name}_probe"))
        // Neither the token file nor the keyset prefs hold anything readable.
        val blob = String(SecureTokenStore.tokenFile(context, name).readBytes(), Charsets.ISO_8859_1)
        assertFalse("at-device-secret" in blob || "rt-device-secret" in blob)
        assertFalse("at-device-secret" in prefsFile(name).readText())
        withStore(name) { store ->
            assertEquals(tokens, store.load()) // a new process reads it back through the Keystore
            store.clear()
            assertNull(store.load())
        }
        SecureTokenStore.wipe(context, name)
        assertFalse(keystoreHas("${name}_master_key"))
        assertFalse(keystoreHas("${name}_probe"))
    }

    @Test
    fun corruptKeysetRecoversSignedOut() {
        val name = "itest_corrupt"
        SecureTokenStore.wipe(context, name)
        withStore(name) { it.save(tokens) }
        context.getSharedPreferences("${name}_keyset_prefs", Context.MODE_PRIVATE).edit()
            .putString("${name}_keyset", "0123456789abcdef0123456789abcdef").commit()
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, AndroidKeystoreAccess(context, name).diagnose())
        withStore(name) { store ->
            assertNull(store.load())
            assertTrue(store.writable) // rebuilt, not the unavailable fallback
            store.save(tokens)
            assertEquals(tokens, store.load())
        }
        SecureTokenStore.wipe(context, name)
    }

    @Test
    fun lostKeystoreKeyIsConfirmedOnlyAfterAMinute() {
        val name = "itest_lostkey"
        SecureTokenStore.wipe(context, name)
        withStore(name) { it.save(tokens) }
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("${name}_master_key")
        // The device's real boot count (Settings.Global.BOOT_COUNT) must be readable, or no lost key is ever confirmed.
        val real = AndroidBootClock(context)
        assertTrue("BOOT_COUNT readable", real.bootCount() >= 0)
        var elapsed = real.elapsedRealtime()
        val clock = object : BootClock {
            override fun bootCount() = real.bootCount()
            override fun elapsedRealtime() = elapsed
        }
        val file = SecureTokenStore.tokenFile(context, name)
        val before = file.readBytes()
        // Real Keystore, canary proves it serves; the missing alias is only suspected the first time.
        fun store(scope: CoroutineScope) =
            KeystoreTokenStore(AndroidKeystoreAccess(context, name, bootClock = clock), sleep = {}) { SecureTokenStore.dataStore(file, scope) }
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                store(scope).load()
                org.junit.Assert.fail("expected TokenStorageBusy on the first sighting")
            } catch (_: TokenStorageBusy) {
            }
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
        assertTrue(file.readBytes().contentEquals(before))
        assertFalse("Tink must not mint a new key over the alias", keystoreHas("${name}_master_key"))
        elapsed += 61_000
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val s = store(scope)
            assertNull(s.load()) // confirmed: wiped and rebuilt, signed out
            s.save(tokens)
            assertEquals(tokens, s.load())
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
        SecureTokenStore.wipe(context, name)
    }

    @Test
    fun appLaunchWithCorruptKeysetShowsSignIn() {
        val name = "itest_launch"
        SecureTokenStore.wipe(context, name)
        withStore(name) { it.save(tokens) }
        context.getSharedPreferences("${name}_keyset_prefs", Context.MODE_PRIVATE).edit()
            .putString("${name}_keyset", "not-a-keyset").commit()
        context.deleteDatabase("itest_launch.db")

        // The app's Graph, built the way App builds it: the constructor must not throw.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val graph = Graph(context, scope, storeName = name, dbFilename = "itest_launch.db")
        runBlocking { graph.tokenManager.load() }
        assertEquals(AuthState.SignedOut, graph.tokenManager.state.value)
        compose.setContent { HomeRoute(graph) }
        compose.onNodeWithText("Sign in").assertExists()
        runBlocking {
            graph.db.close()
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
        SecureTokenStore.wipe(context, name)
    }

    @Test
    fun keystoreFailureWithKeyPresentKeepsTheTokenFile() {
        val name = "itest_busy"
        SecureTokenStore.wipe(context, name)
        withStore(name) { it.save(tokens) }
        val file = SecureTokenStore.tokenFile(context, name)
        val before = file.readBytes()
        val real = AndroidKeystoreAccess(context, name)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, real.diagnose()) // healthy key and keyset
        // The real Keystore with opening failing (busy right after boot): real diagnosis, real wipe.
        val failing = object : KeystoreAccess by real {
            override fun open() = throw java.security.ProviderException("keystore busy")
        }
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val store = KeystoreTokenStore(failing, sleep = {}) { SecureTokenStore.dataStore(file, scope) }
            try {
                store.load()
                org.junit.Assert.fail("expected TokenStorageBusy")
            } catch (_: TokenStorageBusy) {
            }
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
        assertTrue(keystoreHas("${name}_master_key"))
        assertTrue(file.readBytes().contentEquals(before))
        assertTrue(prefsFile(name).exists())
        // Once the Keystore answers, the kept sign-in is readable.
        withStore(name) { assertEquals(tokens, it.load()) }
        SecureTokenStore.wipe(context, name)
    }

    @Test
    fun appLaunchWithMissingKeyShowsStorageNotReady() {
        val name = "itest_launch_busy"
        SecureTokenStore.wipe(context, name)
        withStore(name) { it.save(tokens) }
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("${name}_master_key")
        context.deleteDatabase("itest_launch_busy.db")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val graph = Graph(context, scope, storeName = name, dbFilename = "itest_launch_busy.db")
        runBlocking { runCatching { graph.tokenManager.load() } }
        assertTrue(graph.tokenManager.storage.value.busy)
        assertFalse(graph.tokenManager.ready.value)
        compose.setContent { HomeRoute(graph) }
        compose.onNodeWithText("Secure storage not ready — retrying").assertExists()
        assertTrue(SecureTokenStore.tokenFile(context, name).exists())
        runBlocking {
            graph.db.close()
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
        SecureTokenStore.wipe(context, name)
    }
}
