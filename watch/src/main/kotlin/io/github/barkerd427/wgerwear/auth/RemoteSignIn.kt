package io.github.barkerd427.wgerwear.auth

import android.app.Activity
import android.net.Uri
import androidx.wear.phone.interactions.authentication.OAuthRequest
import androidx.wear.phone.interactions.authentication.OAuthResponse
import androidx.wear.phone.interactions.authentication.RemoteAuthClient
import io.github.barkerd427.wgerwear.BuildConfig
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** The phone-side sign-in did not produce a code (no phone, unsupported, user cancelled, state mismatch). */
class RemoteSignInFailed(message: String) : IOException(message)

/**
 * Auth code + PKCE with the browser on the paired phone (spike pattern, `RemoteAuthClient`).
 *
 * The full authorize URL (client id, scope, PKCE S256 challenge, state, redirect
 * `https://wear.googleapis.com/3p_auth/<applicationId>`) comes from [Oidc.authorizeUrl]; `OAuthRequest`
 * verifies those parameters (it would append `redirect_uri` itself and requires ours to match) and
 * Wear OS routes the redirect back to this app. The code is exchanged on the watch with the verifier,
 * which never leaves it.
 */
class RemoteSignIn(private val oidc: Oidc) {

    suspend fun start(activity: Activity): Tokens {
        val pkce = oidc.pkce()
        val state = UUID.randomUUID().toString()
        val url = oidc.authorizeUrl(REDIRECT, pkce.challenge, state)
        val request = OAuthRequest.Builder(activity).setAuthProviderUrl(Uri.parse(url)).build()
        check(request.redirectUrl == REDIRECT) { "redirect mismatch" }

        val client = RemoteAuthClient.create(activity)
        val response: Uri = try {
            suspendCancellableCoroutine { cont ->
                client.sendAuthorizationRequest(
                    request,
                    activity.mainExecutor,
                    object : RemoteAuthClient.Callback() {
                        override fun onAuthorizationResponse(request: OAuthRequest, response: OAuthResponse) {
                            val uri = response.responseUrl
                            if (uri == null) {
                                cont.resumeWithException(RemoteSignInFailed("remote auth: no response url (error ${response.errorCode})"))
                            } else {
                                cont.resume(uri)
                            }
                        }

                        override fun onAuthorizationError(request: OAuthRequest, errorCode: Int) {
                            val why = when (errorCode) {
                                RemoteAuthClient.ERROR_PHONE_UNAVAILABLE -> "phone unavailable"
                                RemoteAuthClient.ERROR_UNSUPPORTED -> "not supported on this watch"
                                else -> "error $errorCode"
                            }
                            cont.resumeWithException(RemoteSignInFailed("remote auth: $why"))
                        }
                    },
                )
            }
        } finally {
            client.close()
        }
        // The response carries only code/state (or error); never log it.
        response.getQueryParameter("error")?.let { throw RemoteSignInFailed("authorization refused: $it") }
        if (response.getQueryParameter("state") != state) throw RemoteSignInFailed("state mismatch")
        val code = response.getQueryParameter("code") ?: throw RemoteSignInFailed("no code in the response")
        return oidc.exchange(code, pkce.verifier, REDIRECT)
    }

    companion object {
        val REDIRECT = OAuthRequest.WEAR_REDIRECT_URL_PREFIX + BuildConfig.APPLICATION_ID
    }
}
