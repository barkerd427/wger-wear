package io.github.barkerd427.wgerwear

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import android.util.Log
import androidx.lifecycle.lifecycleScope
import io.github.barkerd427.wgerwear.record.RecordHrRoute
import io.github.barkerd427.wgerwear.record.RecordOpen
import io.github.barkerd427.wgerwear.tile.EXTRA_START_TODAY
import io.github.barkerd427.wgerwear.tile.startTodayRequested
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import androidx.core.content.ContextCompat
import io.github.barkerd427.wgerwear.session.HrChoice
import io.github.barkerd427.wgerwear.session.OpenResult
import io.github.barkerd427.wgerwear.session.SessionRoute
import io.github.barkerd427.wgerwear.session.TakeOverScreen
import io.github.barkerd427.wgerwear.session.hrPermission
import io.github.barkerd427.wgerwear.session.SYNCING
import io.github.barkerd427.wgerwear.session.finishUploadLines
import io.github.barkerd427.wgerwear.session.isOver
import io.github.barkerd427.wgerwear.session.syncWhileVisible
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import io.github.barkerd427.wgerwear.auth.SignInActions
import io.github.barkerd427.wgerwear.auth.SignInScreen
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.home.HomeRoute
import io.github.barkerd427.wgerwear.work.KickFrom
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class MainActivity : ComponentActivity() {
    private var afterPermissions: (() -> Unit)? = null

    /**
     * Heart rate, activity and the session notification. A refusal still starts the session, without HR.
     * Lint's fragment check does not apply: this is a ComponentActivity with no fragments (fragment
     * 1.2.4 only arrives transitively through wear-phone-interactions -> wear 1.2.0).
     */
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        afterPermissions?.invoke()
        afterPermissions = null
    }

    private fun withSessionPermissions(then: () -> Unit) {
        val missing = sessionPermissions(Build.VERSION.SDK_INT)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            then()
        } else {
            afterPermissions = then
            permissionRequest.launch(missing.toTypedArray())
        }
    }

    /** The tile's START (`start_today=true`), consumed once. */
    private val startToday = MutableStateFlow(false)

    private fun takeStartToday(i: Intent?, restored: Boolean) {
        if (i == null) return
        val asked = startTodayRequested(i.getBooleanExtra(EXTRA_START_TODAY, false), i.flags, restored)
        i.removeExtra(EXTRA_START_TODAY) // a recreated activity or a relaunch never starts again
        if (asked) startToday.value = true
    }

    /**
     * The app comes forward: `kickOnAppOpen` kicks pending uploads now (a job waiting out its backoff is replaced),
     * and a stale plan outside a workout too.
     */
    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            try {
                (application as App).graph.kickOnAppOpen()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("wger-wear", "upload kick failed: ${e.javaClass.simpleName}")
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeStartToday(intent, restored = false)
    }

    /** §5.2's reopening: a live session shows the All-done page when it exists. */
    private fun reopenSession() {
        (application as App).graph.sessions.active.value?.vm?.takeIf { it.state.value.isOver() == false }?.reopened()
    }

    /**
     * Coming back to this activity (left with the side button, returned to from the launcher or the session's ongoing
     * chip) is reopening too (§5.2). Not called on a recreation (a configuration change goes through [onCreate] with
     * saved state) nor after [onCreate], so a return is reopened once.
     */
    override fun onRestart() {
        super.onRestart()
        reopenSession()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        takeStartToday(intent, restored = savedInstanceState != null)
        val graph = (application as App).graph
        // Opened again (not recreated, say by a font change) while a session runs: §5.2's reopening.
        if (savedInstanceState == null) reopenSession()
        val testToken = debugTestToken()
        val actions = SignInActions(
            phone = { graph.remoteSignIn.start(this) },
            deviceStart = { graph.oidc.deviceStart() },
            deviceAwait = { dc -> graph.oidc.deviceAwait(dc) },
            testToken = testToken,
            onSignedIn = { t -> graph.signedIn(t) },
        )
        setContent {
            MaterialTheme {
                AppScaffold {
                    var signingIn by remember { mutableStateOf(false) }
                    var notice by remember { mutableStateOf<String?>(null) }
                    val scope = rememberCoroutineScope()
                    val active by graph.sessions.active.collectAsState()
                    var inSession by remember { mutableStateOf(graph.sessions.active.value?.vm?.state?.value?.isOver() == false) }
                    var opening by remember { mutableStateOf(false) }
                    var askTakeOver by remember { mutableStateOf(false) }
                    val recording by graph.recorder.active.collectAsState()
                    var inRecording by remember { mutableStateOf(graph.recorder.live()) }
                    var askTakeOverRecord by remember { mutableStateOf(false) }
                    val session = active
                    // Task 7: the end screen's upload lines, and its upload while it is shown.
                    val upload = remember(graph) {
                        // A new FinishState (the heart rate recorded, the hold over) restarts the watch, so its first read
                        // is taken after that change and the lines never combine it with a stale backlog.
                        // Before Finish's own bookkeeping ran (no FinishState yet) nothing is known to be uploaded either.
                        graph.sessions.finish.flatMapLatest { f ->
                            if (f == null) flowOf(listOf(SYNCING)) else graph.backlog.watch().map { finishUploadLines(it, f) }
                        }
                            .stateIn(graph.scope, SharingStarted.WhileSubscribed(5_000), emptyList())
                    }
                    val whileVisible: suspend () -> Unit = remember(graph) {
                        { syncWhileVisible(graph.backlog.watch().map { it.pending }, graph.holding) { graph.kicker.kick(KickFrom.END_SCREEN) } }
                    }
                    // M6: one open at a time; taps while opening are ignored (the controller is idempotent too).
                    fun open(choice: HrChoice?) {
                        if (opening) return
                        opening = true
                        scope.launch {
                            notice = try {
                                when (val r = graph.sessions.open(choice)) {
                                    is OpenResult.Opened -> { inSession = true; null }
                                    OpenResult.OtherAppExercise -> { askTakeOver = true; null }
                                    OpenResult.NothingToday -> "Nothing to start today"
                                    OpenResult.Busy -> { inRecording = true; null } // the recording is shown
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "Could not start (${e.javaClass.simpleName})"
                            } finally {
                                opening = false
                            }
                        }
                    }
                    // Task 10: the talk-test recording; same takeover question and permissions as a session.
                    fun openRecord(choice: HrChoice?) {
                        if (opening) return
                        opening = true
                        scope.launch {
                            notice = try {
                                when (graph.recorder.open(choice)) {
                                    is RecordOpen.Opened -> { inRecording = true; null }
                                    RecordOpen.OtherAppExercise -> { askTakeOverRecord = true; null }
                                    RecordOpen.Busy -> getString(R.string.record_busy)
                                    RecordOpen.SignedOut -> getString(R.string.record_signed_out)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "Could not start (${e.javaClass.simpleName})"
                            } finally {
                                opening = false
                            }
                        }
                    }
                    // Task 10: the tile's START (an explicit tap that opened the app) starts like the home Start.
                    val pendingStart by startToday.collectAsState()
                    LaunchedEffect(pendingStart) {
                        if (!pendingStart) return@LaunchedEffect
                        startToday.value = false
                        graph.tokenManager.ready.first { it }
                        if (graph.signedIn && !opening && !inSession && !inRecording) withSessionPermissions { open(null) }
                    }
                    val rec = recording
                    if (inRecording && rec != null) {
                        RecordHrRoute(rec, graph.scope, onClose = {
                            graph.recorder.close()
                            inRecording = false
                        })
                    } else if (askTakeOverRecord) {
                        TakeOverScreen(onChoice = { c ->
                            askTakeOverRecord = false
                            openRecord(c)
                        })
                    } else if (inSession && session != null) {
                        // Back (§5.2) closes the activity; the session keeps running (it is not closed). The pager takes a
                        // swipe right while it rests on its first page, or from the left edge on any page, as back. The
                        // window's own swipe-to-dismiss stays on (the app's other screens use it); on the first page it may
                        // take the swipe before the pager does: either way the activity finishes once.
                        SessionRoute(
                            session.vm, session.names, graph.scope,
                            onClose = {
                                graph.sessions.close()
                                inSession = false
                            },
                            hrOn = session.hrOn,
                            hrAvailability = session.hrAvailability,
                            onBack = { finish() },
                            upload = upload,
                            whileVisible = whileVisible,
                        )
                    } else if (askTakeOver) {
                        TakeOverScreen(onChoice = { c ->
                            askTakeOver = false
                            open(c)
                        })
                    } else if (signingIn) {
                        SignInScreen(
                            SignInActions(
                                actions.phone, actions.deviceStart, actions.deviceAwait, actions.testToken,
                                onSignedIn = { t -> actions.onSignedIn(t); signingIn = false },
                            ),
                        )
                    } else {
                        HomeRoute(
                            graph,
                            onSignIn = { signingIn = true },
                            onSignOut = {
                                scope.launch {
                                    notice = try {
                                        graph.signOut()
                                        null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        "Sign-out failed (${e.javaClass.simpleName}); try again"
                                    }
                                }
                            },
                            onReset = {
                                scope.launch {
                                    notice = try {
                                        graph.resetSignIn()
                                        null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        "Reset did not help: secure storage still unavailable"
                                    }
                                }
                            },
                            notice = notice,
                            onStart = { if (!opening) withSessionPermissions { open(null) } },
                            onRecord = { if (!opening) withSessionPermissions { openRecord(null) } },
                        )
                    }
                }
            }
        }
    }

    /**
     * Debug builds only: `testAccessToken` / `testRefreshToken` intent extras (the instrumentation
     * args, passed on by the emulator test scripts) enable "Use test token". Release builds never
     * read them, and neither does a debug build pointed at a non-local server (W-12, B-M5: any app on
     * the watch can send the launcher these extras).
     */
    private fun debugTestToken(): (() -> Tokens)? {
        if (!testTokensAccepted(BuildConfig.DEBUG, BuildConfig.WGER_BASE_URL)) return null
        val access = intent?.getStringExtra(EXTRA_TEST_ACCESS) ?: return null
        val refresh = intent?.getStringExtra(EXTRA_TEST_REFRESH) ?: return null
        // Unknown expiry: assume allauth's default lifetime; a 401 refreshes anyway.
        return { Tokens(access, refresh, Instant.now().plusSeconds(Oidc.DEFAULT_EXPIRES_S), Oidc.SCOPES) }
    }

    companion object {
        /** Runtime permissions a session asks for: heart rate (API 36: health.READ_HEART_RATE, else BODY_SENSORS), activity, notifications. */
        fun sessionPermissions(sdk: Int): List<String> = buildList {
            add(hrPermission(sdk))
            add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (sdk >= 33) add("android.permission.POST_NOTIFICATIONS") // Manifest.permission.POST_NOTIFICATIONS is API 33
        }

        /** The development servers the test-token extras may sign in to (as `HrGate`'s local hosts). */
        private val LOCAL_HOSTS = setOf("10.0.2.2", "localhost", "127.0.0.1")

        /** W-12: test tokens are read only by a debug build whose wger base URL is a local dev server. */
        fun testTokensAccepted(debug: Boolean, baseUrl: String): Boolean =
            debug && runCatching { java.net.URI(baseUrl.trim()).host }.getOrNull()?.lowercase() in LOCAL_HOSTS

        const val EXTRA_TEST_ACCESS = "testAccessToken"
        const val EXTRA_TEST_REFRESH = "testRefreshToken"
    }
}
