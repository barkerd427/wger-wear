package io.github.barkerd427.wgerwear.home

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import io.github.barkerd427.wgerwear.R
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.auth.AuthState
import io.github.barkerd427.wgerwear.session.Centered
import io.github.barkerd427.wgerwear.session.ListTextInset
import io.github.barkerd427.wgerwear.session.RoundList
import io.github.barkerd427.wgerwear.core.auth.StorageStatus
import java.time.Duration
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.core.sync.TodayView
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.session.uploadLines
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest

sealed interface HomeState {
    data object Loading : HomeState
    /** [expired]: the server refused the session (F17); signing in again resumes the paused queues. */
    data class SignIn(val expired: Boolean) : HomeState
    data class Workout(val label: String, val firstExercise: String?, val stale: Boolean) : HomeState
    data class Rest(val stale: Boolean) : HomeState
    data object NoPlan : HomeState
    /** Malformed rows were skipped: never shown as a rest day. */
    data object PartlyUnreadable : HomeState
    data object Done : HomeState
    /** The token store cannot be read yet (Keystore busy). [resetOffered]: see [storageBusyState] (reviews R1b, C1). */
    data class StorageBusy(val resetOffered: Boolean) : HomeState
}

/** [uploads]: what waits to upload and why (small centered lines above the [footer]). */
data class HomeUi(val state: HomeState, val footer: String?, val uploads: List<String> = emptyList()) {
    companion object {
        const val HR_REFUSED = "HR not accepted by server"
        const val HR_EXPIRED = "HR too old to upload"
        const val HR_LOCAL = "HR stays on the watch"
        const val PARTLY_UNREADABLE = "Plan partly unreadable — check the phone app"
        const val MAY_HAVE_CHANGED = "may have changed"
        const val STORAGE_BUSY = "Secure storage not ready — retrying"
        const val RESET = "Reset sign-in (unsent data on this watch is deleted)"
        const val RESET_CONFIRM = "Tap again to reset"
        const val START = "Start"
        val RESET_AFTER: Duration = Duration.ofMinutes(5)
        const val RESET_AFTER_FAILURES = 5
        val BUSY_TICK: Duration = Duration.ofSeconds(30)
    }
}

/**
 * Home screen state from the auth state, today's view (null while loading), `kv["hr_refused"]`, the
 * production HR gate and what waits to upload. Signed out shows no upload lines; an expired sign-in shows the
 * counts but not the problem (the sign-in is the problem).
 */
fun homeUi(auth: AuthState, view: TodayView?, hrRefused: Int, sinkEnabled: Boolean, backlog: UploadBacklog = UploadBacklog.EMPTY): HomeUi {
    val state = when {
        auth == AuthState.SignedOut -> HomeState.SignIn(expired = false)
        auth == AuthState.NeedsSignIn -> HomeState.SignIn(expired = true)
        view == null -> HomeState.Loading
        else -> when (val t = view.today) {
            is Today.Workout -> if (view.done) HomeState.Done else HomeState.Workout(t.day.label, view.firstExercise, t.stale)
            is Today.Rest -> HomeState.Rest(t.stale)
            is Today.NoPlan -> if (t.partlyUnreadable) HomeState.PartlyUnreadable else HomeState.NoPlan
        }
    }
    val footer = when {
        !sinkEnabled -> HomeUi.HR_LOCAL
        hrRefused > 0 -> HomeUi.HR_REFUSED
        backlog.hrExpired > 0 -> HomeUi.HR_EXPIRED
        else -> null
    }
    val uploads = when (auth) {
        AuthState.SignedOut -> emptyList()
        AuthState.NeedsSignIn -> uploadLines(backlog, showProblem = false)
        else -> uploadLines(backlog)
    }
    return HomeUi(state, footer, uploads)
}

/**
 * The busy state. A reset is offered only after BOTH [HomeUi.RESET_AFTER_FAILURES] failed reads AND
 * [HomeUi.RESET_AFTER] busy (review C1): the app's retry backoff alone reaches five failures in about a
 * minute, and a short boot-time hiccup must not invite wiping unsent data. [nowElapsedMs] and
 * [StorageStatus.sinceElapsedMs] are on the elapsed clock (`SystemClock.elapsedRealtime`), never the
 * wall clock, so setting the clock cannot bring the offer forward.
 */
fun storageBusyState(status: StorageStatus, nowElapsedMs: Long): HomeState.StorageBusy {
    val since = status.sinceElapsedMs
    return HomeState.StorageBusy(
        resetOffered = status.failures >= HomeUi.RESET_AFTER_FAILURES &&
            since != null && nowElapsedMs - since >= HomeUi.RESET_AFTER.toMillis(),
    )
}

/**
 * Re-emits a busy status every [period] until it changes, so the time half of [storageBusyState]
 * re-evaluates on time even when no new failed read arrives. A status that is not busy emits once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<StorageStatus>.tickWhileBusy(period: Duration = HomeUi.BUSY_TICK): Flow<StorageStatus> = transformLatest { status ->
    emit(status)
    while (status.busy) {
        delay(period.toMillis())
        emit(status)
    }
}

/** What the home screen reads; the app's `Graph` implements it, tests use a fake. */
interface HomeSource {
    val home: Flow<HomeUi>
}

@Composable
fun HomeRoute(
    source: HomeSource,
    onSignIn: () -> Unit = {},
    onSignOut: () -> Unit = {},
    onReset: () -> Unit = {},
    notice: String? = null,
    onStart: () -> Unit = {},
    onRecord: () -> Unit = {},
) {
    val ui by remember(source) { source.home }.collectAsState(initial = HomeUi(HomeState.Loading, null))
    HomeScreen(ui, onSignIn, onSignOut, onReset, notice, onStart, onRecord)
}

@Composable
fun HomeScreen(
    ui: HomeUi,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onReset: () -> Unit = {},
    notice: String? = null,
    onStart: () -> Unit = {},
    onRecord: () -> Unit = {},
) {
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    RoundList(resetKey = ui.state::class) {
        when (val s = ui.state) {
            HomeState.Loading -> item { CircularProgressIndicator() }
            is HomeState.SignIn -> {
                if (s.expired) item { Centered("wger needs you to sign in again") }
                item { Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) { Text("Sign in") } }
            }
            is HomeState.Workout -> {
                item { ListHeader { Text(s.label) } }
                s.firstExercise?.let { item { Centered(it) } }
                if (s.stale) item { Centered(HomeUi.MAY_HAVE_CHANGED) }
                item { Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text(HomeUi.START) } }
            }
            is HomeState.Rest -> {
                item { ListHeader { Text("Rest day") } }
                if (s.stale) item { Centered(HomeUi.MAY_HAVE_CHANGED) }
            }
            HomeState.NoPlan -> item { ListHeader { Text("No plan") } }
            HomeState.PartlyUnreadable -> item { Centered(HomeUi.PARTLY_UNREADABLE) }
            HomeState.Done -> item { ListHeader { Text("Done ✓") } }
            is HomeState.StorageBusy -> {
                item { Centered(HomeUi.STORAGE_BUSY) }
                if (s.resetOffered) {
                    item {
                        Button(
                            onClick = { if (confirmReset) onReset() else confirmReset = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (confirmReset) HomeUi.RESET_CONFIRM else HomeUi.RESET) }
                    }
                }
            }
        }
        notice?.let { n -> item { Centered(n) } }
        for (line in ui.uploads) {
            item { Text(line, Modifier.padding(horizontal = ListTextInset), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
        }
        ui.footer?.let { f ->
            item { Text(f, Modifier.padding(horizontal = ListTextInset), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
        }
        if (ui.state !is HomeState.SignIn && ui.state != HomeState.Loading && ui.state !is HomeState.StorageBusy) {
            // Task 10: the talk-test recording; the chat guides the test.
            item {
                FilledTonalButton(onClick = onRecord, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.record_menu))
                }
            }
            item {
                Button(
                    onClick = { if (confirmSignOut) onSignOut() else confirmSignOut = true },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (confirmSignOut) "Sign out: unsent data is deleted" else "Sign out") }
            }
        }
    }
}
