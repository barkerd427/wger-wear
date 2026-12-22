package io.github.barkerd427.wgerwear.session

import android.os.SystemClock
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScreenScaffoldDefaults
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.HrReading
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.SessionViewModel
import io.github.barkerd427.wgerwear.core.session.hrDisplay
import io.github.barkerd427.wgerwear.core.session.hrDisplays
import java.math.BigDecimal
import java.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.sqrt

const val SESSION_LIST_TAG = "session-list"
const val FINISH = "Finish"
const val FINISH_CONFIRM = "Tap again to finish"
const val ADD_SET = "Add set"
const val HR_OFF = "Heart rate off"
const val TAKE_OVER_QUESTION = "Another app is recording a workout."
const val TAKE_OVER = "Take over (ends it)"
const val WITHOUT_HR = "Continue without heart rate"

/** 62.5 -> "62.5", 60.0 -> "60". */
fun fmt(d: Double): String = BigDecimal.valueOf(d).stripTrailingZeros().toPlainString()

/** wger `weight_unit`: 2 = lb, otherwise kg. */
fun weightLabel(unit: Int?): String = if (unit == 2) "lb" else "kg"

/** wger `repetitions_unit`: 4 = minutes, otherwise repetitions. */
fun repsLabel(unit: Int?): String = if (unit == 4) "min" else "reps"

/**
 * The session screens for [vm]'s state. Actions run in [scope] (the app scope in the app, so leaving
 * the screen never cancels a write half way). [onBack]: back from the exercise pages (§5.2).
 */
@Composable
fun SessionRoute(
    vm: SessionViewModel,
    names: Map<Long, String>,
    scope: CoroutineScope,
    onClose: () -> Unit,
    hrOn: StateFlow<Boolean>? = null,
    hrAvailability: StateFlow<HrAvailability>? = null,
    onBack: (() -> Unit)? = null,
    /** The end screen's upload lines (Task 7): "Syncing…", "Everything uploaded ✓", refusals. */
    upload: StateFlow<List<String>>? = null,
    /** Runs while the end screen is shown (RESUMED); cancelled when it is left, started again on return. */
    whileVisible: (suspend () -> Unit)? = null,
    /** The elapsed clock the pages' Log and Skip guards are measured on. */
    now: () -> Long = SystemClock::elapsedRealtime,
) {
    val state by vm.state.collectAsState()
    val readingFlow = remember(vm) { vm.reading ?: MutableStateFlow(null) }
    val hrFlow = remember(hrOn) { hrOn ?: MutableStateFlow(true) }
    val availabilityFlow = remember(hrAvailability) { hrAvailability ?: MutableStateFlow(HrAvailability.UNKNOWN) }
    val hr = rememberHrDisplay(hrFlow, readingFlow, availabilityFlow)
    fun act(block: suspend SessionViewModel.() -> Unit) {
        scope.launch { vm.block() }
    }
    val actions = remember(vm, scope) {
        WorkoutActions(
            onSelectPage = vm::selectPage,
            onAdjust = vm::adjust,
            onLog = { i -> act { logSet(i) } },
            onSkip = { act { skipRest() } },
            onAddSet = vm::addSet,
            onFinish = { act { finish() } },
            onOpenEdit = vm::openEdit,
        )
    }
    val editActions = remember(vm, scope) {
        EditActions(onAdjust = vm::adjustEdit, onSave = { act { saveEdit() } }, onCancel = vm::cancelEdit)
    }
    val uploadFlow = remember(upload) { upload ?: MutableStateFlow(emptyList()) }
    val uploadLines by uploadFlow.collectAsState()
    if (state is SessionState.Finished && whileVisible != null) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle, whileVisible) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { whileVisible() }
        }
    }
    val editing = state is SessionState.EditSet
    // True only in the first composition after the edit closed: the pages composed then guard Log and Skip from the start.
    val wasEditing = remember { BooleanArray(1) }
    val guardFromStart = wasEditing[0] && !editing
    wasEditing[0] = editing
    // Back for the edit belongs to the route: the edit screen leaves at touch slop, before the swipe that cancels it ends.
    EditBackHost(editing = editing, saving = (state as? SessionState.EditSet)?.edit?.saving == true, onCancel = vm::cancelEdit) {
        when (val s = state) {
            SessionState.Idle -> SessionList { item { CircularProgressIndicator() } }
            is SessionState.EditSet -> EditSetScreen(s, editActions)
            is SessionState.Strength -> WorkoutScreen(s.workout, names, hr, actions, now = now, onBack = onBack, guardFromStart = guardFromStart)
            is SessionState.Timed -> TimedScreen(s, hr, onFinish = { act { finish() } })
            is SessionState.IdlePrompt -> IdlePromptScreen(onContinue = { act { continueSession() } }, onFinish = { act { finish() } })
            SessionState.DoneToday -> Message("Done today ✓", onClose)
            is SessionState.Finished -> Message(listOfNotNull("Session saved", s.note).joinToString("\n"), onClose, uploadLines)
            SessionState.Ended -> Message("Session ended: the wger account changed", onClose)
        }
    }
}

/** "Finish" needs two taps (M8): the first turns it into "Tap again to finish". */
@Composable
fun FinishButton(onFinish: () -> Unit) {
    var armed by remember { mutableStateOf(false) }
    val label = if (armed) FINISH_CONFIRM else FINISH
    FilledTonalButton(onClick = { if (armed) onFinish() else armed = true }, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

/** No activity for a while (fix I5): Continue or Finish. */
@Composable
fun IdlePromptScreen(onContinue: () -> Unit, onFinish: () -> Unit) = SessionList {
    item { ListHeader { Text("Still training?") } }
    item { Centered("No answer in 5 minutes ends the session at your last activity.") }
    item { Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("Continue") } }
    item { FinishButton(onFinish) }
}

/** Another app's exercise: never taken over without asking (fix I3). */
@Composable
fun TakeOverScreen(onChoice: (HrChoice) -> Unit) = SessionList {
    item { Centered(TAKE_OVER_QUESTION) }
    item { Button(onClick = { onChoice(HrChoice.WITHOUT_HR) }, modifier = Modifier.fillMaxWidth()) { Text(WITHOUT_HR) } }
    item { FilledTonalButton(onClick = { onChoice(HrChoice.TAKE_OVER) }, modifier = Modifier.fillMaxWidth()) { Text(TAKE_OVER) } }
}

/** A scrolling list tagged [SESSION_LIST_TAG]. */
@Composable
fun SessionList(content: TransformingLazyColumnScope.() -> Unit) = RoundList(Modifier.testTag(SESSION_LIST_TAG), content = content)

/**
 * The app's scrolling list (every list screen uses it), kept inside the round screen (spec §4.6; the
 * cause is in docs/testing.md, Clipping). Text in the list never comes closer to the screen's side than
 * a button's label: the list's side padding plus [ListTextInset]. On a round screen that text is inside
 * the circle only in a horizontal band around the middle, so the list starts at the band's top (instead
 * of the scaffold's 10 % padding, where the circle is narrower than a row). Like every Wear OS list it
 * fills the screen and scrolls under the round bottom edge, with the scaffold's bottom padding (at least the band's bottom strip) so the
 * last item can scroll clear of it. A new [resetKey] (the screen's state, say) brings a fresh scroll
 * position: the new state appears from its top.
 */
@Composable
fun RoundList(modifier: Modifier = Modifier, resetKey: Any? = null, content: TransformingLazyColumnScope.() -> Unit) {
    val listState = key(resetKey) { rememberTransformingLazyColumnState() }
    val direction = LocalLayoutDirection.current
    val config = LocalConfiguration.current
    ScreenScaffold(scrollState = listState) { padding ->
        val start = padding.calculateStartPadding(direction)
        val end = padding.calculateEndPadding(direction)
        val band = roundBand(config.screenWidthDp, config.screenHeightDp, config.isScreenRound, maxOf(start, end) + ListTextInset)
        TransformingLazyColumn(
            state = listState,
            contentPadding = if (band == null) {
                padding
            } else {
                PaddingValues(
                    start = start,
                    end = end,
                    top = maxOf(padding.calculateTopPadding(), band.top),
                    // Room for the last row to scroll up out of the strip under the round bottom edge, into the band.
                    bottom = maxOf(padding.calculateBottomPadding(), band.belowBottom),
                )
            },
            modifier = modifier.fillMaxSize(),
            content = content,
        )
    }
}

/** How far text stays from the screen's sides on the app's screens: the scaffold's side padding plus [ListTextInset]. */
@Composable
fun roundTextSide(): Dp = ScreenScaffoldDefaults.contentPadding.calculateStartPadding(LocalLayoutDirection.current) + ListTextInset

/** How far text in a [RoundList] stays from the list's sides: a button's label inset. */
val ListTextInset: Dp = ButtonDefaults.ButtonHorizontalPadding

/**
 * The part of a round screen where a line [inset] from both sides is inside the circle: from [top] down to
 * [belowBottom] above the bottom edge. Lists start at [top]; below [belowBottom] is where they scroll under
 * the round edge (the clipping test does not check that strip).
 */
data class RoundBand(val top: Dp, val belowBottom: Dp)

/** [RoundBand] for a screen of [widthDp] x [heightDp]; null when the screen is not round (every row fits). */
fun roundBand(widthDp: Int, heightDp: Int, round: Boolean, inset: Dp): RoundBand? {
    if (!round) return null
    val r = minOf(widthDp, heightDp) / 2.0
    val fromCentre = r - inset.value
    val half = if (fromCentre <= 0) r else sqrt(r * r - fromCentre * fromCentre)
    val edge = ceil(heightDp / 2.0 - half).toFloat().coerceAtLeast(0f).dp
    return RoundBand(top = edge, belowBottom = edge)
}

/** A centered text item of a [RoundList], inset by [ListTextInset] like a button's label. */
@Composable
fun Centered(text: String) {
    Text(text, modifier = Modifier.fillMaxWidth().padding(horizontal = ListTextInset), textAlign = TextAlign.Center)
}

@Composable
fun Message(text: String, onClose: () -> Unit, lines: List<String> = emptyList()) = SessionList {
    item { ListHeader { Text(text, textAlign = TextAlign.Center) } }
    for (line in lines) item { Centered(line) }
    item { Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Close") } }
}

/**
 * The heart-rate line's state: [hrDisplays] over the flows, re-evaluated every second so a number turns
 * old without a new sample. Collected only while [lifecycle] is STARTED, so a stopped or screen-off app
 * does not tick; on return the flow restarts and re-evaluates at once. One [clock] serves the initial
 * value and the ticker.
 */
@Composable
fun rememberHrDisplay(
    hrOn: StateFlow<Boolean>,
    reading: StateFlow<HrReading?>,
    availability: StateFlow<HrAvailability>,
    clock: Clock = Clock.systemUTC(),
    lifecycle: LifecycleOwner = LocalLifecycleOwner.current,
): HrDisplay {
    val flow = remember(hrOn, reading, availability, clock) { hrDisplays(hrOn, reading, availability, clock) }
    val initial = remember(flow) { hrDisplay(hrOn.value, reading.value, availability.value, clock.instant()) }
    return flow.collectAsStateWithLifecycle(initial, lifecycle).value
}

/**
 * The elapsed clock, read at once and every 500 ms, only while [lifecycle] is at least STARTED. Each
 * return to STARTED reads at once, so a screen shown again is never stale. [key] restarts the clock.
 */
@Composable
fun rememberElapsedNow(
    key: Any?,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    lifecycle: LifecycleOwner = LocalLifecycleOwner.current,
): Long {
    var now by remember { mutableLongStateOf(elapsed()) }
    LaunchedEffect(key, lifecycle) {
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = elapsed()
                delay(500)
            }
        }
    }
    return now
}
