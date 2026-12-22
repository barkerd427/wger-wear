package io.github.barkerd427.wgerwear.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import io.github.barkerd427.wgerwear.core.auth.TokenStorageBusy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review R1a/R1c: what counts as a confirmed Keystore or keyset failure. Real prefs, fake Keystore probes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class KeystoreDiagnosisTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "diag_tokens"
    private val boot = FakeBootClock()

    private class FakeBootClock : BootClock {
        var count = 3
        var elapsed = 1_000_000L
        override fun bootCount() = count
        override fun elapsedRealtime() = elapsed
    }

    private class FakeProbes : KeystoreProbes {
        var canaryWorks = true
        /** Successive answers of hasMasterAlias (the last one repeats). */
        var aliasAnswers = mutableListOf(true)
        var masterWorks = mutableListOf(true)
        var parseFailure: Exception? = null
        var parses = 0
        override fun canaryRoundTrip() {
            if (!canaryWorks) throw ProviderException("keystore busy")
        }
        override fun hasMasterAlias() = if (aliasAnswers.size > 1) aliasAnswers.removeAt(0) else aliasAnswers[0]
        override fun masterRoundTrip() {
            val ok = if (masterWorks.size > 1) masterWorks.removeAt(0) else masterWorks[0]
            if (!ok) throw ProviderException("master busy")
        }
        override fun parseKeyset(hex: String) {
            parses++
            parseFailure?.let { throw it }
        }
    }

    private val probes = FakeProbes()
    private fun access() = AndroidKeystoreAccess(context, name, probes, boot)
    private val tokenFile: File get() = SecureTokenStore.tokenFile(context, name)

    @Before
    fun storedSignIn() {
        context.getSharedPreferences("${name}_keyset_prefs", Context.MODE_PRIVATE).edit().putString("${name}_keyset", "abcd").commit()
        context.getSharedPreferences("${name}_keystore_state", Context.MODE_PRIVATE).edit().clear().commit()
        tokenFile.parentFile!!.mkdirs()
        tokenFile.writeBytes(byteArrayOf(1, 2, 3, 4))
    }

    @Test
    fun aliasMissingWhileCanaryFailsIsUnconfirmedAndKeepsTheTokenFile() {
        probes.canaryWorks = false
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        // Through the store: busy, nothing wiped.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = KeystoreTokenStore(access(), sleep = {}) { SecureTokenStore.dataStore(tokenFile, scope) }
            runBlocking {
                try {
                    store.load()
                    fail("expected TokenStorageBusy")
                } catch (_: TokenStorageBusy) {
                }
            }
        } finally {
            scope.cancel()
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), tokenFile.readBytes())
        assertEquals("abcd", context.getSharedPreferences("${name}_keyset_prefs", Context.MODE_PRIVATE).getString("${name}_keyset", null))
    }

    @Test
    fun openNeverLetsTinkBuildOverAMissingAlias() {
        probes.aliasAnswers = mutableListOf(false)
        try {
            access().open()
            fail("expected GeneralSecurityException")
        } catch (e: GeneralSecurityException) {
            assertTrue(e.message!!.contains("alias"))
        }
        assertEquals("abcd", context.getSharedPreferences("${name}_keyset_prefs", Context.MODE_PRIVATE).getString("${name}_keyset", null))
    }

    @Test
    fun aliasMissingMustRepeatAMinuteApart() {
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose()) // first sighting recorded
        boot.elapsed += 59_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed += 1_000
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, access().diagnose())
    }

    @Test
    fun aStaleSightingIsRefreshedNotConfirmed() {
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose()) // first sighting
        boot.elapsed += 30 * 60_000 + 1
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose()) // too old: becomes the new sighting
        boot.elapsed += 59_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose()) // measured from the refresh
        boot.elapsed += 1_000
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, access().diagnose())
    }

    @Test
    fun aRepeatAtTheEndOfTheWindowStillConfirms() {
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed += 30 * 60_000
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, access().diagnose())
    }

    @Test
    fun aSightingFromAnotherBootIsRefreshedNotConfirmed() {
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        // Rebooted: elapsedRealtime restarted, and by chance lands 2 min past the old value.
        boot.count += 1
        boot.elapsed += 120_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed += 60_000
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, access().diagnose()) // a minute after the new-boot sighting
    }

    @Test
    fun anElapsedTimeGoingBackwardsIsRefreshedNotConfirmed() {
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed -= 120_000 // cannot happen within one boot; never trusted
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed += 60_000
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, access().diagnose())
    }

    @Test
    fun aWallClockJumpHasNoEffect() {
        // A sighting in the old wall-clock format, an hour "ago" (what a forward NTP jump looked like).
        context.getSharedPreferences("${name}_keystore_state", Context.MODE_PRIVATE).edit()
            .putLong("master_missing_since_ms", System.currentTimeMillis() - 3_600_000).commit()
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose()) // only now is the first sighting
        boot.elapsed += 5_000 // the wall clock may have jumped any amount; 5 s really passed
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed += 55_000
        assertEquals(KeystoreDiagnosis.CONFIRMED_BROKEN, access().diagnose())
    }

    @Test
    fun anUnreadableBootCountNeverConfirmsAMissingAlias() {
        boot.count = -1
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        boot.elapsed += 120_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
    }

    @Test
    fun aliasBackOnRecheckClearsTheSuspicion() {
        probes.aliasAnswers = mutableListOf(false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        // A busy blip: missing on the first look, present after the second canary.
        probes.aliasAnswers = mutableListOf(false, true)
        boot.elapsed += 120_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose()) // keyset parses: not about it
        // The earlier sighting is gone: a new "missing" starts the minute again.
        probes.aliasAnswers = mutableListOf(false)
        boot.elapsed += 1_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
    }

    @Test
    fun onlyRealTagOrParseFailuresAfterAWorkingReprobeAreConfirmed() {
        val cases = listOf(
            AEADBadTagException("tag mismatch") to KeystoreDiagnosis.CONFIRMED_BROKEN,
            GeneralSecurityException("Parse keyset failed") to KeystoreDiagnosis.CONFIRMED_BROKEN,
            GeneralSecurityException("invalid keyset, corrupted key material") to KeystoreDiagnosis.CONFIRMED_BROKEN,
            IllegalArgumentException("not hex") to KeystoreDiagnosis.CONFIRMED_BROKEN,
            ProviderException("keystore flapping") to KeystoreDiagnosis.UNCONFIRMED,
            java.security.KeyStoreException("system error") to KeystoreDiagnosis.UNCONFIRMED,
            GeneralSecurityException("something else") to KeystoreDiagnosis.UNCONFIRMED,
        )
        for ((failure, expected) in cases) {
            probes.parseFailure = failure
            probes.masterWorks = mutableListOf(true)
            assertEquals(failure.toString(), expected, access().diagnose())
        }
        // A tag failure while the master key stops working on the re-probe: not confirmed.
        probes.parseFailure = AEADBadTagException("tag mismatch")
        probes.masterWorks = mutableListOf(true, false)
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        // Master key not working at all: never reaches the parse.
        probes.masterWorks = mutableListOf(false)
        val before = probes.parses
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        assertEquals(before, probes.parses)
    }

    @Test
    fun nothingStoredIsNeverConfirmed() {
        context.getSharedPreferences("${name}_keyset_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        tokenFile.delete()
        probes.aliasAnswers = mutableListOf(false)
        boot.elapsed += 10 * 60_000
        assertEquals(KeystoreDiagnosis.UNCONFIRMED, access().diagnose())
        assertFalse(tokenFile.exists())
    }
}
