package io.github.barkerd427.wgerwear.core.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OidcTest {
    private val base = "http://wger.test"
    private val now = Instant.parse("2026-11-01T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneId.of("UTC"))
    private val json = headersOf("Content-Type", "application/json")

    /** Requests seen by the fake server: path and decoded form body. */
    private val seen = mutableListOf<Pair<String, Map<String, String>>>()

    private fun oidc(handler: suspend MockRequestHandleScope.(HttpRequestData, Map<String, String>) -> HttpResponseData): Oidc {
        val engine = MockEngine { req ->
            val form = parseQueryString(String(req.body.toByteArray())).entries().associate { it.key to it.value.single() }
            seen += req.url.encodedPath to form
            // allauth/oauthlib refuses a charset parameter with invalid_request (local stack).
            assertEquals("application/x-www-form-urlencoded", req.body.contentType.toString())
            handler(req, form)
        }
        return Oidc(HttpClient(engine), base, "wger-wear", clock)
    }

    // allauth.idp.oidc token answer (shape recorded on the local stack; values fake).
    private val tokenBody =
        """{"access_token":"at-1","token_type":"Bearer","expires_in":3600,"scope":"openid profile api:read api:write","refresh_token":"rt-1","id_token":"x.y.z"}"""

    @Test
    fun authorizeUrlHasS256AndScopes() {
        val o = Oidc(HttpClient(MockEngine { error("no request expected") }), base, "wger-wear", clock)
        val p = o.pkce()
        assertTrue(p.verifier.length in 43..128)
        assertTrue(p.verifier.matches(Regex("^[A-Za-z0-9._~-]+$")))
        val expected = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(p.verifier.toByteArray(Charsets.US_ASCII)))
        assertEquals(expected, p.challenge)
        assertNotEquals(p.verifier, o.pkce().verifier)

        val redirect = "https://wear.googleapis.com/3p_auth/io.github.barkerd427.wgerwear"
        val url = Url(o.authorizeUrl(redirect, p.challenge, "st-1"))
        assertEquals("/identity/o/authorize", url.encodedPath)
        assertEquals("wger.test", url.host)
        assertEquals("code", url.parameters["response_type"])
        assertEquals("wger-wear", url.parameters["client_id"])
        assertEquals(redirect, url.parameters["redirect_uri"])
        assertEquals("openid profile api:read api:write", url.parameters["scope"])
        assertEquals(p.challenge, url.parameters["code_challenge"])
        assertEquals("S256", url.parameters["code_challenge_method"])
        assertEquals("st-1", url.parameters["state"])
    }

    @Test
    fun exchangeParsesTokens() = runBlocking {
        val o = oidc { _, _ -> respond(tokenBody, HttpStatusCode.OK, json) }
        val t = o.exchange("code-1", "verifier-1", "http://localhost:8765/callback")
        assertEquals("at-1", t.access)
        assertEquals("rt-1", t.refresh)
        assertEquals(now.plusSeconds(3600), t.accessExpiresAt)
        assertEquals(setOf("openid", "profile", "api:read", "api:write"), t.scopes)
        val (path, form) = seen.single()
        assertEquals("/identity/o/api/token", path)
        assertEquals(
            mapOf(
                "grant_type" to "authorization_code", "code" to "code-1", "redirect_uri" to "http://localhost:8765/callback",
                "client_id" to "wger-wear", "code_verifier" to "verifier-1",
            ),
            form,
        )
        // Tokens never end up in logs through toString().
        assertTrue("at-1" !in t.toString() && "rt-1" !in t.toString())
    }

    @Test
    fun refreshKeepsOldRefreshWhenNotRotated() = runBlocking {
        val o = oidc { _, _ -> respond("""{"access_token":"at-2","expires_in":60,"token_type":"Bearer"}""", HttpStatusCode.OK, json) }
        val t = o.refresh("rt-1")
        assertEquals("at-2", t.access)
        assertEquals("rt-1", t.refresh)
        assertEquals(Oidc.SCOPES, t.scopes)
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "rt-1", "client_id" to "wger-wear"), seen.single().second)
    }

    @Test
    fun refreshInvalidGrantThrowsGrantRevoked() = runBlocking {
        val o = oidc { _, _ -> respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest, json) }
        try {
            o.refresh("rt-dead")
            fail("expected GrantRevoked")
        } catch (_: GrantRevoked) {
        }
    }

    @Test
    fun refreshOtherClientErrorIsRefusalAndServerErrorIsTransient() = runBlocking {
        val refused = oidc { _, _ -> respond("""{"error":"invalid_client"}""", HttpStatusCode.Unauthorized, json) }
        try {
            refused.refresh("rt")
            fail("expected OidcRefused")
        } catch (e: OidcRefused) {
            assertEquals("invalid_client", e.error)
        }
        val down = oidc { _, _ -> respond("<html>bad gateway</html>", HttpStatusCode.BadGateway) }
        try {
            down.refresh("rt")
            fail("expected IOException")
        } catch (_: java.io.IOException) {
        }
    }

    @Test
    fun devicePollPendingThenToken() = runBlocking {
        var polls = 0
        val o = oidc { req, form ->
            when (req.url.encodedPath) {
                "/identity/o/api/device/code" -> {
                    assertEquals(mapOf("client_id" to "wger-wear", "scope" to "openid profile api:read api:write"), form)
                    respond(
                        """{"device_code":"dc-1","user_code":"ABCD-EFGH","verification_uri":"$base/identity/o/device",""" +
                            """"verification_uri_complete":"$base/identity/o/device?code=ABCD-EFGH","expires_in":600,"interval":5}""",
                        HttpStatusCode.OK, json,
                    )
                }
                "/identity/o/api/token" -> {
                    assertEquals(
                        mapOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to "dc-1", "client_id" to "wger-wear"),
                        form,
                    )
                    polls++
                    when (polls) {
                        1 -> respond("""{"error":"authorization_pending"}""", HttpStatusCode.BadRequest, json)
                        2 -> respond("""{"error":"slow_down"}""", HttpStatusCode.BadRequest, json)
                        else -> respond(tokenBody, HttpStatusCode.OK, json)
                    }
                }
                else -> error("unexpected ${req.url}")
            }
        }
        val dc = o.deviceStart()
        assertEquals("dc-1", dc.deviceCode)
        assertEquals("ABCD-EFGH", dc.userCode)
        assertEquals("$base/identity/o/device", dc.verificationUri)
        assertEquals("$base/identity/o/device?code=ABCD-EFGH", dc.verificationUriComplete)
        assertEquals(5, dc.intervalS)
        assertEquals(600, dc.expiresIn)
        assertNull(o.devicePoll(dc))
        assertNull(o.devicePoll(dc)) // slow_down is still "not yet"
        assertEquals("at-1", o.devicePoll(dc)!!.access)

        // deviceAwait honours the interval and adds 5 s on slow_down (RFC 8628 3.5).
        polls = 0
        val sleeps = mutableListOf<Long>()
        val t = o.deviceAwait(dc) { ms -> sleeps += ms }
        assertEquals("at-1", t.access)
        assertEquals(listOf(5_000L, 5_000L, 10_000L), sleeps)
    }

    @Test
    fun deviceAwaitRetriesNetworkErrorsUntilExpiry() = runBlocking {
        var polls = 0
        val o = oidc { _, _ ->
            polls++
            when (polls) {
                1 -> throw java.io.IOException("wifi blip")
                2 -> respond("<html>bad gateway</html>", HttpStatusCode.BadGateway)
                3 -> respond("<html>proxy</html>", HttpStatusCode.TooManyRequests)
                4 -> respond("""{"error":"slow_down"}""", HttpStatusCode.BadRequest, json)
                5 -> throw java.io.IOException("again")
                else -> respond(tokenBody, HttpStatusCode.OK, json)
            }
        }
        val dc = DeviceCode("dc-1", "ABCD", "$base/identity/o/device", null, 5, 600)
        val sleeps = mutableListOf<Long>()
        assertEquals("at-1", o.deviceAwait(dc) { sleeps += it }.access)
        assertEquals(listOf(5_000L, 5_000L, 5_000L, 5_000L, 10_000L, 10_000L), sleeps)

        // Errors all the way: gives up as expired_token once expires_in has passed.
        val down = oidc { _, _ -> throw java.io.IOException("offline") }
        val short = DeviceCode("dc-2", "WXYZ", "$base/identity/o/device", null, 5, 12)
        val waits = mutableListOf<Long>()
        try {
            down.deviceAwait(short) { waits += it }
            fail("expected DeviceFlowFailed")
        } catch (e: DeviceFlowFailed) {
            assertEquals("expired_token", e.error)
        }
        assertEquals(listOf(5_000L, 5_000L, 5_000L), waits)
    }

    @Test
    fun deviceExpiredThrows() = runBlocking {
        val dc = DeviceCode("dc-1", "ABCD", "$base/identity/o/device", null, 5, 600)
        for (err in listOf("expired_token", "access_denied")) {
            val o = oidc { _, _ -> respond("""{"error":"$err"}""", HttpStatusCode.BadRequest, json) }
            try {
                o.devicePoll(dc)
                fail("expected DeviceFlowFailed for $err")
            } catch (e: DeviceFlowFailed) {
                assertEquals(err, e.error)
            }
        }
    }

    @Test
    fun subjectFromUserinfo() = runBlocking {
        val engine = MockEngine { req ->
            assertEquals("/identity/o/api/userinfo", req.url.encodedPath)
            assertEquals("Bearer at-1", req.headers["Authorization"])
            respond("""{"sub":"7","preferred_username":"watchtest"}""", HttpStatusCode.OK, json)
        }
        assertEquals("7", Oidc(HttpClient(engine), base, "wger-wear", clock).subject("at-1"))
        val refused = Oidc(HttpClient(MockEngine { respond("", HttpStatusCode.Unauthorized) }), base, "wger-wear", clock)
        try {
            refused.subject("at-1")
            fail("expected OidcRefused")
        } catch (_: OidcRefused) {
        }
        // Stored with the pair, and the codec keeps it.
        val t = Tokens("a", "r", now, Oidc.SCOPES, subject = "7")
        assertEquals(t, Tokens.decode(t.encode()))
    }

    @Test
    fun revokePostsRefreshToken() = runBlocking {
        val o = oidc { _, _ -> respond("", HttpStatusCode.OK) }
        o.revoke("rt-1")
        val (path, form) = seen.single()
        assertEquals("/identity/o/api/revoke", path)
        assertEquals(mapOf("token" to "rt-1", "token_type_hint" to "refresh_token", "client_id" to "wger-wear"), form)
    }

    /** W-10 (B-M1): the access token is revoked with its own hint. */
    @Test
    fun revokePostsAccessTokenWithItsHint() = runBlocking {
        val o = oidc { _, _ -> respond("", HttpStatusCode.OK) }
        o.revoke("at-1", Oidc.ACCESS_TOKEN)
        val (path, form) = seen.single()
        assertEquals("/identity/o/api/revoke", path)
        assertEquals(mapOf("token" to "at-1", "token_type_hint" to "access_token", "client_id" to "wger-wear"), form)
    }
}
