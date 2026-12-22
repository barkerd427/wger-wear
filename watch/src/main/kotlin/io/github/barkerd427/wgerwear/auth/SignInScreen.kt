package io.github.barkerd427.wgerwear.auth

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.auth.DeviceCode
import io.github.barkerd427.wgerwear.core.auth.DeviceFlowFailed
import io.github.barkerd427.wgerwear.core.auth.OidcRefused
import io.github.barkerd427.wgerwear.core.auth.TokenStorageBusy
import io.github.barkerd427.wgerwear.core.auth.TokenStorageUnavailable
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.session.Centered
import io.github.barkerd427.wgerwear.session.RoundList
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the sign-in screen needs; [phone] and [deviceStart]/[deviceAwait] wrap `RemoteSignIn` and `Oidc`. */
class SignInActions(
    val phone: suspend () -> Tokens,
    val deviceStart: suspend () -> DeviceCode,
    val deviceAwait: suspend (DeviceCode) -> Tokens,
    /** Debug builds only, and only when a test token was passed (instrumentation args). */
    val testToken: (() -> Tokens)?,
    val onSignedIn: suspend (Tokens) -> Unit,
)

private sealed interface SignInUi {
    data object Idle : SignInUi
    data object Phone : SignInUi
    data object Starting : SignInUi
    data class Code(val dc: DeviceCode) : SignInUi
    data class Failed(val message: String) : SignInUi
}

/**
 * "Sign in on phone" (RemoteAuthClient, auth code + PKCE), "Use a code instead" (device grant: the
 * user opens the verification page on any device and enters the code) and, in debug builds with a
 * test token, "Use test token". Tokens are never shown or logged; only the user code is displayed.
 */
@Composable
fun SignInScreen(actions: SignInActions) {
    var ui by remember { mutableStateOf<SignInUi>(SignInUi.Idle) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    fun run(start: SignInUi, block: suspend () -> Tokens) {
        job?.cancel()
        ui = start
        job = scope.launch {
            ui = try {
                actions.onSignedIn(block())
                SignInUi.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceFlowFailed) {
                SignInUi.Failed(if (e.error == "access_denied") "Sign-in was denied" else "The code expired")
            } catch (e: TokenStorageBusy) {
                SignInUi.Failed("Secure storage busy, try again")
            } catch (e: TokenStorageUnavailable) {
                SignInUi.Failed("Secure storage unavailable on this watch")
            } catch (e: OidcRefused) {
                SignInUi.Failed("Sign-in refused (${e.error})")
            } catch (e: Exception) {
                SignInUi.Failed("Sign-in failed (${e.javaClass.simpleName})")
            }
        }
    }

    RoundList(resetKey = ui::class) {
        item { ListHeader { Text("wger") } }
        when (val s = ui) {
            SignInUi.Phone, SignInUi.Starting -> {
                item { CircularProgressIndicator() }
                item { Centered(if (s == SignInUi.Phone) "Continue on your phone" else "Getting a code…") }
            }
            is SignInUi.Code -> {
                item { Centered("Open ${s.dc.verificationUri}") }
                item { Centered("Enter ${s.dc.userCode}") }
                item { CircularProgressIndicator() }
            }
            is SignInUi.Failed -> item { Centered(s.message) }
            SignInUi.Idle -> Unit
        }
        item {
            Button(onClick = { run(SignInUi.Phone) { actions.phone() } }, modifier = Modifier.fillMaxWidth()) {
                Text("Sign in on phone")
            }
        }
        item {
            Button(
                onClick = {
                    run(SignInUi.Starting) {
                        val dc = actions.deviceStart()
                        ui = SignInUi.Code(dc)
                        actions.deviceAwait(dc)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Use a code instead") }
        }
        actions.testToken?.let { token ->
            item {
                Button(onClick = { run(SignInUi.Starting) { token() } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Use test token")
                }
            }
        }
    }
}
