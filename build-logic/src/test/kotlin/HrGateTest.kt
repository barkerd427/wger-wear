import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HrGateTest {
    @Test
    fun localUrlsAllowed() {
        for (url in listOf("http://10.0.2.2:8000", "http://localhost:8000", "http://127.0.0.1:8000")) {
            assertTrue(url, HrGate.hrSinkAllowed(url, false))
        }
    }

    @Test
    fun remoteUnconfirmedFails() {
        try {
            HrGate.hrSinkAllowed("https://example.org", false)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("-Pwger.deviceSourceConfirmed=true"))
        }
    }

    @Test
    fun remoteConfirmedAllowed() {
        assertTrue(HrGate.hrSinkAllowed("https://example.org", true))
    }

    @Test
    fun unparsableUrlShowsRawValueInMessage() {
        try {
            HrGate.hrSinkAllowed("not a url", false)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("wger.baseUrl not a url is not local"))
        }
    }

    /** W-11 (B-M3): a release build needs an https base URL; http, even to localhost, fails the build. */
    @Test
    fun releaseNeedsHttps() {
        assertEquals("https://gym.example.org", HrGate.releaseBaseUrl("https://gym.example.org"))
        for (url in listOf("http://gym.example.org", "http://localhost:8000", "http://10.0.2.2:8000", "gym.example.org", "ftp://x", "")) {
            try {
                HrGate.releaseBaseUrl(url)
                fail("expected IllegalStateException for $url")
            } catch (e: IllegalStateException) {
                assertTrue(e.message, e.message!!.contains("https"))
            }
        }
    }

    @Test
    fun releaseWithoutABaseUrlFails() {
        try {
            HrGate.releaseBaseUrl(null)
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("-Pwger.baseUrl"))
        }
    }

    /** W-15 (C-I1): release signing comes from Gradle properties (or env); a missing one fails clearly. */
    @Test
    fun releaseSigningNeedsAllFourValues() {
        val all = mapOf(
            "wger.signing.storeFile" to "/tmp/k.jks", "wger.signing.storePassword" to "a",
            "wger.signing.keyAlias" to "wear", "wger.signing.keyPassword" to "b",
        )
        assertEquals(ReleaseSigning("/tmp/k.jks", "a", "wear", "b"), HrGate.releaseSigning { all[it] })
        for (missing in all.keys) {
            try {
                HrGate.releaseSigning { if (it == missing) null else all[it] }
                fail("expected IllegalStateException without $missing")
            } catch (e: IllegalStateException) {
                assertTrue(e.message, e.message!!.contains(missing))
                assertTrue("names the env alternative: ${e.message}", e.message!!.contains("WGER_SIGNING_"))
            }
        }
    }
}
