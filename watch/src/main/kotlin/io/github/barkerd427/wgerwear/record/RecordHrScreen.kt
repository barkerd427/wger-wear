package io.github.barkerd427.wgerwear.record

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.R
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.record.stageOf
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.session.Centered
import io.github.barkerd427.wgerwear.session.ListTextInset
import io.github.barkerd427.wgerwear.session.hrLine
import io.github.barkerd427.wgerwear.session.rememberElapsedNow
import io.github.barkerd427.wgerwear.session.rememberHrDisplay
import io.github.barkerd427.wgerwear.session.roundBand
import io.github.barkerd427.wgerwear.session.roundTextSide
import io.github.barkerd427.wgerwear.session.SessionList
import io.github.barkerd427.wgerwear.session.clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

const val RECORD_STOP_TAG = "record-stop"

/** The talk test's Stop never shrinks below a button's minimum height. */
val STOP_MIN_HEIGHT: Dp = ButtonDefaults.Height

/** The recording's screens for [rec]. Actions run in [scope] (the app scope, so leaving never cancels a write). */
@Composable
fun RecordHrRoute(rec: ActiveRecording, scope: CoroutineScope, onClose: () -> Unit) {
    val state by rec.vm.state.collectAsState()
    val hr = rememberHrDisplay(rec.hrOn, rec.vm.reading, rec.hrAvailability)
    RecordHrScreen(
        state, hr,
        onStop = { scope.launch { rec.vm.stop() } },
        onContinue = { scope.launch { rec.vm.continueRecording() } },
        onClose = onClose,
    )
}

/**
 * The talk-test recording (decision 13): the chat asks the questions; the watch shows the stage clock
 * (stage number and time within the stage), live bpm and "Answer the assistant in chat after each
 * stage", above a full-screen Stop that is always visible (no scrolling). Stop shows the chat's
 * `talk_safety` text and ends the recording; the end offers only Close. [nowElapsedMs]: a fixed time (tests), else the live clock.
 */
@Composable
fun RecordHrScreen(
    state: RecordState,
    hr: HrDisplay,
    nowElapsedMs: Long? = null,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    onStop: () -> Unit,
    onContinue: () -> Unit,
    onClose: () -> Unit,
) {
    val now = nowElapsedMs ?: rememberElapsedNow(state, elapsed)
    when (state) {
        RecordState.Idle -> StopLayout(onStop) { Centered(stringResource(R.string.record_title)) }
        is RecordState.Recording -> StopLayout(onStop) {
            val inMs = (now - state.startedAtElapsedMs).coerceAtLeast(0)
            val stage = stageOf(inMs, state.stageMinutes)
            val inStageS = (inMs - (stage - 1) * state.stageMinutes * 60_000L) / 1000
            Text(
                stringResource(R.string.record_stage, stage, clock(inStageS)),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = ListTextInset),
            )
            Centered(hrLine(hr))
            Text(
                stringResource(R.string.record_answer_in_chat),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = ListTextInset),
            )
        }
        is RecordState.IdlePrompt -> StopLayout(onStop) {
            Centered(stringResource(R.string.record_still))
            CompactButton(onClick = onContinue) { Text(stringResource(R.string.record_continue)) }
        }
        is RecordState.Stopped -> SessionList {
            item { Centered(state.text) }
            state.note?.let { n ->
                item { Text(n, Modifier.padding(horizontal = ListTextInset), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
            }
            item { Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.record_close)) } }
        }
        RecordState.Ended -> SessionList {
            item { Centered(stringResource(R.string.record_ended)) }
            item { Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.record_close)) } }
        }
    }
}

/**
 * [content] above the middle of the screen, below it one large Stop (one tap), never scrolled away.
 * Text keeps the lists' side inset ([roundTextSide]). Stop is never shorter than [STOP_MIN_HEIGHT]; within
 * that, [content] does not start above the round band's top ([roundBand]): when it is taller than the top
 * half (a small screen at a large font) it pushes the Stop down instead of running up into the narrow top
 * of the circle, until Stop is at its minimum.
 */
@Composable
private fun StopLayout(onStop: () -> Unit, content: @Composable () -> Unit) {
    val side = roundTextSide()
    val config = LocalConfiguration.current
    val band = roundBand(config.screenWidthDp, config.screenHeightDp, config.isScreenRound, side)
    Layout(
        content = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = side - ListTextInset),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { content() }
            Button(
                onClick = onStop,
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag(RECORD_STOP_TAG),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(
                    stringResource(R.string.record_stop),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { (top, stop), constraints ->
        val edge = 12.dp.roundToPx()
        val gap = 4.dp.roundToPx()
        val height = constraints.maxHeight
        val text = top.measure(constraints.copy(minWidth = 0, minHeight = 0))
        // Stop's minimum height comes first; the text gets what is left, and starts above the band
        // rather than squeeze Stop when it does not fit below the band's top.
        val stopTopMax = height - edge - STOP_MIN_HEIGHT.roundToPx()
        val wanted = maxOf(height / 2 - gap / 2 - text.height, band?.top?.roundToPx() ?: edge)
        val stopTop = minOf(wanted + text.height + gap, stopTopMax)
        val textTop = stopTop - gap - text.height
        val button = stop.measure(Constraints.fixed(constraints.maxWidth, (height - edge - stopTop).coerceAtLeast(0)))
        layout(constraints.maxWidth, height) {
            text.place(0, textTop)
            button.place(0, stopTop)
        }
    }
}
