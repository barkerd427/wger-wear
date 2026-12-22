package io.github.barkerd427.wgerwear.auth

import io.github.barkerd427.wgerwear.MainActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** W-12 (B-M5): the debug test-token extras are read only by a debug build pointed at a local server. */
class TestTokenGateTest {
    @Test
    fun onlyDebugBuildsAgainstALocalServer() {
        for (url in listOf("http://10.0.2.2:8000", "http://localhost:8000", "http://127.0.0.1:8000")) {
            assertTrue(url, MainActivity.testTokensAccepted(debug = true, baseUrl = url))
            assertFalse("release: $url", MainActivity.testTokensAccepted(debug = false, baseUrl = url))
        }
        for (url in listOf("https://wger.example.org", "https://10.0.2.2.example.org", "not a url", "")) {
            assertFalse(url, MainActivity.testTokensAccepted(debug = true, baseUrl = url))
        }
    }
}
