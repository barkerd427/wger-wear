package io.github.barkerd427.wgerwear.core.auth

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Parameters
import io.ktor.http.content.TextContent
import io.ktor.http.formUrlEncode
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One wger OIDC grant. [needsSignIn] is the persisted F17 pause: the server refused a fresh token or
 * the refresh token, and nothing may refresh or send until the user signs in again.
 *
 * [toString] never prints a token (the default data-class one would put them in logs).
 */
data class Tokens(
    val access: String,
    val refresh: String,
    val accessExpiresAt: Instant,
    val scopes: Set<String>,
    val needsSignIn: Boolean = false,
    /** The wger account (`sub` from userinfo) these tokens belong to; null until resolved at sign-in. */
    val subject: String? = null,
) {
    override fun toString() =
        "Tokens(access=<redacted>, refresh=<redacted>, accessExpiresAt=$accessExpiresAt, scopes=$scopes, needsSignIn=$needsSignIn, subject=$subject)"

    /** JSON for the encrypted store. */
    fun encode(): String = buildJsonObject {
        put("v", JsonPrimitive(1))
        put("access", JsonPrimitive(access))
        put("refresh", JsonPrimitive(refresh))
        put("access_expires_at", JsonPrimitive(accessExpiresAt.toString()))
        put("scopes", JsonArray(scopes.sorted().map(::JsonPrimitive)))
        put("needs_sign_in", JsonPrimitive(needsSignIn))
        subject?.let { put("sub", JsonPrimitive(it)) }
    }.toString()

    companion object {
        fun decode(s: String): Tokens {
            val o = Json.parseToJsonElement(s).jsonObject
            return Tokens(
                access = o.getValue("access").jsonPrimitive.content,
                refresh = o.getValue("refresh").jsonPrimitive.content,
                accessExpiresAt = Instant.parse(o.getValue("access_expires_at").jsonPrimitive.content),
                scopes = (o["scopes"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet(),
                needsSignIn = (o["needs_sign_in"] as? JsonPrimitive)?.booleanOrNull ?: false,
                subject = (o["sub"] as? JsonPrimitive)?.content,
            )
        }
    }
}

/** PKCE pair (RFC 7636): 43-char base64url verifier, S256 challenge. */
class Pkce(val verifier: String, val challenge: String) {
    override fun toString() = "Pkce(<redacted>)"
}

/** RFC 8628 device authorization answer. */
data class DeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val intervalS: Int,
    val expiresIn: Int,
) {
    override fun toString() = "DeviceCode(deviceCode=<redacted>, userCode=$userCode, verificationUri=$verificationUri, intervalS=$intervalS, expiresIn=$expiresIn)"
}

/** The token endpoint answered `invalid_grant` to a refresh: the grant was revoked, expired or already rotated. */
class GrantRevoked : Exception("refresh token refused (invalid_grant)")

/** Any other OAuth error answer (a 4xx with an OAuth `error` code). Not transient: retrying will not help. */
class OidcRefused(val error: String, val status: Int) : Exception("OIDC refused: $error (HTTP $status)")

/** The device grant ended without tokens: `expired_token` or `access_denied`. */
class DeviceFlowFailed(val error: String) : Exception("device authorization failed: $error")

/**
 * wger 2.7's allauth.idp.oidc provider, public client [clientId] (no secret):
 *  - authorize `/identity/o/authorize` (auth code + PKCE S256),
 *  - token `/identity/o/api/token` (authorization_code, refresh_token, device_code grants),
 *  - device `/identity/o/api/device/code` (user page `/identity/o/device`),
 *  - revoke `/identity/o/api/revoke`.
 *
 * Errors: `invalid_grant` on refresh -> [GrantRevoked]; another OAuth `error` code -> [OidcRefused];
 * 5xx, 408, 429, a 4xx without an OAuth `error`, a non-JSON 2xx and network errors -> [IOException]
 * (transient). Nothing here logs a token.
 */
class Oidc(
    private val http: HttpClient,
    private val baseUrl: String,
    private val clientId: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val random = SecureRandom()

    fun pkce(): Pkce {
        val bytes = ByteArray(32).also(random::nextBytes)
        val verifier = b64(bytes)
        return Pkce(verifier, challengeOf(verifier))
    }

    fun authorizeUrl(redirect: String, challenge: String, state: String): String =
        URLBuilder("$baseUrl/identity/o/authorize").apply {
            parameters.append("response_type", "code")
            parameters.append("client_id", clientId)
            parameters.append("redirect_uri", redirect)
            parameters.append("scope", SCOPE)
            parameters.append("code_challenge", challenge)
            parameters.append("code_challenge_method", "S256")
            parameters.append("state", state)
        }.buildString()

    suspend fun exchange(code: String, verifier: String, redirect: String): Tokens = tokens(
        form(
            "$baseUrl/identity/o/api/token",
            parameters {
                append("grant_type", "authorization_code")
                append("code", code)
                append("redirect_uri", redirect)
                append("client_id", clientId)
                append("code_verifier", verifier)
            },
        ),
        previousRefresh = null,
    )

    /** A refresh answer without `refresh_token` (no rotation) keeps [refresh]. */
    suspend fun refresh(refresh: String): Tokens {
        val res = form(
            "$baseUrl/identity/o/api/token",
            parameters {
                append("grant_type", "refresh_token")
                append("refresh_token", refresh)
                append("client_id", clientId)
            },
        )
        if (!res.status.isSuccess() && errorCode(res) == "invalid_grant") throw GrantRevoked()
        return tokens(res, previousRefresh = refresh) // other refusals: OidcRefused; 408/429/non-OAuth 4xx: IOException
    }

    suspend fun deviceStart(): DeviceCode {
        val res = form(
            "$baseUrl/identity/o/api/device/code",
            parameters {
                append("client_id", clientId)
                append("scope", SCOPE)
            },
        )
        val o = jsonOrThrow(res)
        return DeviceCode(
            deviceCode = o.str("device_code") ?: throw IOException("device/code: no device_code"),
            userCode = o.str("user_code") ?: throw IOException("device/code: no user_code"),
            verificationUri = o.str("verification_uri") ?: "$baseUrl/identity/o/device",
            verificationUriComplete = o.str("verification_uri_complete"),
            intervalS = (o["interval"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 5,
            expiresIn = (o["expires_in"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 600,
        )
    }

    private sealed interface Poll {
        data class Done(val tokens: Tokens) : Poll
        data object Pending : Poll
        data object SlowDown : Poll
    }

    private suspend fun poll(dc: DeviceCode): Poll {
        val res = form(
            "$baseUrl/identity/o/api/token",
            parameters {
                append("grant_type", DEVICE_GRANT)
                append("device_code", dc.deviceCode)
                append("client_id", clientId)
            },
        )
        if (res.status.isSuccess()) return Poll.Done(tokens(res, previousRefresh = null))
        return when (val err = errorCode(res)) {
            "authorization_pending" -> Poll.Pending
            "slow_down" -> Poll.SlowDown
            "expired_token", "access_denied" -> throw DeviceFlowFailed(err)
            else -> if (transient(res.status.value, err)) throw IOException("device poll: HTTP ${res.status.value}") else throw OidcRefused(err!!, res.status.value)
        }
    }

    /** One poll: tokens, or null while the user has not confirmed yet (`authorization_pending`, `slow_down`). */
    suspend fun devicePoll(dc: DeviceCode): Tokens? = (poll(dc) as? Poll.Done)?.tokens

    /**
     * Polls every `interval` seconds (plus 5 s after each `slow_down`, RFC 8628 3.5) until tokens or
     * [DeviceFlowFailed]; gives up with `expired_token` after `expires_in` of waiting. Transient
     * failures ([IOException]) are retried at the same interval.
     */
    suspend fun deviceAwait(dc: DeviceCode, sleep: suspend (Long) -> Unit = { delay(it) }): Tokens {
        var intervalMs = dc.intervalS.coerceAtLeast(1) * 1000L
        var waited = 0L
        while (true) {
            if (waited >= dc.expiresIn * 1000L) throw DeviceFlowFailed("expired_token")
            sleep(intervalMs)
            waited += intervalMs
            // A network error, 5xx or non-OAuth answer (watch Wi-Fi blips) is retried until the code expires.
            val p = try {
                poll(dc)
            } catch (_: IOException) {
                Poll.Pending
            }
            when (p) {
                is Poll.Done -> return p.tokens
                Poll.Pending -> Unit
                Poll.SlowDown -> intervalMs += 5_000L
            }
        }
    }

    /**
     * The account's `sub` from `/identity/o/api/userinfo`, authenticated with [access]. Used at every
     * sign-in (the device grant answer carries no id_token on wger 2.7, so userinfo is the one source).
     */
    suspend fun subject(access: String): String {
        val res = http.get("$baseUrl/identity/o/api/userinfo") { bearerAuth(access) }
        if (res.status.value == 401 || res.status.value == 403) throw OidcRefused("invalid_token", res.status.value)
        val sub = jsonOrThrow(res)["sub"] as? JsonPrimitive
        return sub?.content?.takeIf { it.isNotBlank() } ?: throw IOException("userinfo without sub")
    }

    /**
     * RFC 7009: revokes [token] ([REFRESH_TOKEN]: the grant; [ACCESS_TOKEN]: the bearer token, W-10).
     * Best effort for callers; throws only on network errors or 5xx.
     */
    suspend fun revoke(token: String, hint: String = REFRESH_TOKEN) {
        val res = form(
            "$baseUrl/identity/o/api/revoke",
            parameters {
                append("token", token)
                append("token_type_hint", hint)
                append("client_id", clientId)
            },
        )
        if (res.status.value >= 500) throw IOException("revoke: HTTP ${res.status.value}")
    }

    /**
     * A form POST with `Content-Type: application/x-www-form-urlencoded` exactly: allauth.idp.oidc
     * (oauthlib) answers `invalid_request` when a charset parameter is appended, which Ktor's
     * `submitForm` does (seen on the local stack, 2026-10-26).
     */
    private suspend fun form(url: String, params: Parameters): HttpResponse =
        http.post(url) { setBody(TextContent(params.formUrlEncode(), ContentType.Application.FormUrlEncoded)) }

    private suspend fun tokens(res: HttpResponse, previousRefresh: String?): Tokens {
        val o = jsonOrThrow(res)
        val access = o.str("access_token") ?: throw IOException("token answer without access_token")
        val refresh = o.str("refresh_token") ?: previousRefresh ?: throw IOException("token answer without refresh_token")
        val expiresIn = (o["expires_in"] as? JsonPrimitive)?.longOrNull ?: DEFAULT_EXPIRES_S
        val scopes = o.str("scope")?.split(' ')?.filter { it.isNotBlank() }?.toSet() ?: SCOPES
        return Tokens(access, refresh, clock.instant().plusSeconds(expiresIn), scopes)
    }

    private suspend fun jsonOrThrow(res: HttpResponse): JsonObject {
        val code = res.status.value
        if (code >= 500) throw IOException("OIDC endpoint: HTTP $code")
        val obj = runCatching { Json.parseToJsonElement(res.bodyAsText()) as? JsonObject }.getOrNull()
        if (!res.status.isSuccess()) {
            val err = obj?.str("error")
            if (transient(code, err)) throw IOException("OIDC endpoint: HTTP $code")
            throw OidcRefused(err!!, code)
        }
        return obj ?: throw IOException("OIDC endpoint: HTTP $code without a JSON object")
    }

    /**
     * Not an OAuth refusal: 5xx, 408 and 429, or a 4xx without an OAuth `error` code (a proxy's HTML
     * page, a framework 404). Retrying later may work, so it never pauses sign-in.
     */
    private fun transient(status: Int, error: String?) = status >= 500 || status == 408 || status == 429 || error == null

    private suspend fun errorCode(res: HttpResponse): String? =
        runCatching { (Json.parseToJsonElement(res.bodyAsText()) as? JsonObject)?.str("error") }.getOrNull()

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        const val SCOPE = "openid profile api:read api:write"
        val SCOPES: Set<String> = SCOPE.split(' ').toSet()
        const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

        /** RFC 7009 `token_type_hint` values. */
        const val REFRESH_TOKEN = "refresh_token"
        const val ACCESS_TOKEN = "access_token"

        /** allauth.idp.oidc's default access token lifetime, used when `expires_in` is missing. */
        const val DEFAULT_EXPIRES_S = 3600L

        private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun challengeOf(verifier: String): String =
            b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }
}
