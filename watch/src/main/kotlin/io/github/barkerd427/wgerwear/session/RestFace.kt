package io.github.barkerd427.wgerwear.session

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import kotlinx.coroutines.delay

const val REST_FACE_TAG = "rest-face"
const val REST_RING_TAG = "rest-ring"

/** How often the countdown and the ring are redrawn. */
private const val TICK_MS = 250L

/**
 * The rest face of page [index] (§4.3), one screen tall: heart rate, "Rest" and the time left, the page's "Next"
 * lines, Skip and the dots, inside a ring at the screen edge that empties as the rest runs down. [now] is the
 * elapsed clock the timer's end is measured on. Skip ignores taps before [skipGuardUntil] (on [now]).
 */
@Composable
fun RestFace(
    workout: Workout,
    index: Int,
    names: Map<Long, String>,
    timer: RestTimer,
    hr: HrDisplay,
    now: () -> Long,
    height: Dp,
    top: Dp,
    skipGuardUntil: Long = Long.MIN_VALUE,
    onSkip: () -> Unit,
) {
    // The elapsed clock. Read only by the countdown, the ring's drawing and its once-a-second semantics, so the
    // face itself does not recompose as it ticks; ticks wait for a frame, so they stop when nothing is drawn.
    val clockMs = remember { mutableLongStateOf(now()) }
    LaunchedEffect(timer) {
        while (true) {
            withFrameMillis { }
            clockMs.longValue = now()
            delay(TICK_MS)
        }
    }
    val next = nextLines(workout, index, names)
    Box(Modifier.fillMaxWidth().height(height)) {
        RestRing(timer, clockMs)
        Face(REST_FACE_TAG, workout, height, top) {
            HeartRate(hr)
            Text(restLabel(timer), style = MaterialTheme.typography.bodySmall.trimmed(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Countdown(timer, clockMs)
            FaceTitle(next.first)
            next.second?.let { FaceLine(it, MaterialTheme.typography.bodySmall) }
            Button(
                onClick = { if (now() >= skipGuardUntil) onSkip() },
                modifier = Modifier.height(LOG_HEIGHT),
                label = { Text(SKIP, maxLines = 1) },
            )
        }
    }
}

/** Milliseconds of [timer] left at [clockMs]. */
private fun leftMs(timer: RestTimer, clockMs: Long): Long = (timer.endsAtElapsedMs - clockMs).coerceAtLeast(0)

/** The share of [timer] left with [leftMs] to go, 0 to 1. */
private fun share(timer: RestTimer, leftMs: Long): Float =
    if (timer.seconds > 0) (leftMs / (timer.seconds * 1000f)).coerceIn(0f, 1f) else 0f

/** Whole seconds left, rounded up. */
@Composable
private fun secondsLeft(timer: RestTimer, clockMs: LongState): Long {
    val left by remember(timer, clockMs) { derivedStateOf { (leftMs(timer, clockMs.longValue) + 999) / 1000 } }
    return left
}

/** The time left, m:ss; recomposes once a second. */
@Composable
private fun Countdown(timer: RestTimer, clockMs: LongState) = BigNumeral(clock(secondsLeft(timer, clockMs)))

/** The ring at the screen edge, emptying as the rest runs down: drawn every tick, described once a second. */
@Composable
private fun RestRing(timer: RestTimer, clockMs: LongState) {
    val left = secondsLeft(timer, clockMs)
    val track = MaterialTheme.colorScheme.surfaceContainer
    val arc = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier.fillMaxSize().testTag(REST_RING_TAG).semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(share(timer, left * 1000), 0f..1f)
        },
    ) {
        val w = RING_WIDTH.toPx()
        val box = Size(size.width - w, size.height - w)
        val at = Offset(w / 2, w / 2)
        drawArc(track, 0f, 360f, useCenter = false, topLeft = at, size = box, style = Stroke(w))
        val part = share(timer, leftMs(timer, clockMs.longValue))
        drawArc(arc, -90f, 360f * part, useCenter = false, topLeft = at, size = box, style = Stroke(w, cap = StrokeCap.Round))
    }
}

/** The ring's thickness. */
private val RING_WIDTH = 4.dp
