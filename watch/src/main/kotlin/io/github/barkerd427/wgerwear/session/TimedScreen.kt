package io.github.barkerd427.wgerwear.session

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.SessionState

/**
 * A cardio or mobility day: elapsed time, live bpm and the plan's comment (the zone text) verbatim.
 * "Finish" logs one log in whole minutes.
 */
@Composable
fun TimedScreen(
    state: SessionState.Timed,
    hr: HrDisplay,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    onFinish: () -> Unit,
) {
    val now = rememberElapsedNow(state, elapsed)
    val elapsedS = ((now - state.startedAtElapsedMs) / 1000).coerceAtLeast(0)
    SessionList {
        item { ListHeader { Text(clock(elapsedS)) } }
        item { Centered(hrLine(hr)) }
        state.plannedMinutes?.let { m -> item { Centered("Planned $m min") } }
        if (state.zoneText.isNotEmpty()) item { Centered(state.zoneText) }
        item { FinishButton(onFinish) }
    }
}
