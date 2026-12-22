package io.github.barkerd427.wgerwear.session

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.timeTextCurvedText
import androidx.wear.compose.material3.timeTextSeparator
import io.github.barkerd427.wgerwear.R
import io.github.barkerd427.wgerwear.core.session.ExercisePage
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.doneSets
import io.github.barkerd427.wgerwear.core.session.editableOn
import io.github.barkerd427.wgerwear.core.session.finishConfirmLabel
import io.github.barkerd427.wgerwear.core.sync.LogRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance

/** The page's vertically scrolling container. */
const val PAGE_SCROLL_TAG = "page-scroll"
const val SET_FACE_TAG = "set-face"
const val DONE_FACE_TAG = "done-face"
const val ALL_DONE_TAG = "all-done"

/** The sets done so far, above the face; [DONE_HINT_TAG]: the time text's "▲2" (described "2 sets done above"); [doneSetTag]: done set n (1-based). */
const val DONE_SETS_TAG = "done-sets"
const val DONE_HINT_TAG = "done-hint"
fun doneSetTag(n: Int) = "done-set-$n"

/** The "Finish workout" button of a page. */
const val FINISH_BUTTON_TAG = "finish-workout"

/** Log ignores taps this long after its face appears without the wearer causing it (a tap aimed at Skip must not log). */
const val LOG_GUARD_MS = 700L

/** A selected adjuster row is released after this long unused (§4.2). */
const val SELECTION_RELEASE_MS = 5_000L

/** "adjust-weight" | "adjust-reps" | "adjust-rir"; its children "<tag>-minus", "<tag>-value", "<tag>-plus". */
fun adjusterTag(field: Field): String = when (field) {
    Field.WEIGHT -> "adjust-weight"
    Field.REPS -> "adjust-reps"
    Field.RIR -> "adjust-rir"
}

/**
 * What the exercise pages and the All-done page ask of the session. Log, adjust and Add set name the page they were
 * tapped on (the All-done page names the current exercise): the session acts only when that page is the current
 * exercise, and otherwise only makes it current.
 */
class WorkoutActions(
    val onSelectPage: (Int) -> Unit = {},
    val onAdjust: (page: Int, field: Field, steps: Int) -> Unit = { _, _, _ -> },
    val onLog: (page: Int) -> Unit = {},
    val onSkip: () -> Unit = {},
    val onAddSet: (page: Int) -> Unit = {},
    val onFinish: () -> Unit = {},
    val onOpenEdit: (page: Int, logId: String) -> Unit = { _, _ -> },
)

/**
 * Page [index] of [workout]. [names]: exercise id to name; a missing or empty name is unknown. [active]: this is
 * the page the pager rests on. [now]: the elapsed clock, for the rest face's countdown and ring.
 *
 * One vertically scrolling column ([PAGE_SCROLL_TAG]): first the sets done so far ([DONE_SETS_TAG], when there are
 * any; a tap on one the watch can edit calls [WorkoutActions.onOpenEdit]), then the face, exactly one screen tall (the
 * set face of an open exercise, §4.1, the finished face, §4.4, or, while the session rests, the rest face, §4.3), then
 * the rest of the page (§4.2). With done sets, the curved time text at the top reads "▲2 · 10:54". The page opens on the face, from its first frame;
 * the crown turned back or a swipe down shows the done sets. The crown scrolls
 * the page, or adjusts the selected adjuster row. The selection, its release timer and the armed Finish are
 * the page's own; they reset when the page stops being [active] and when the exercise's next set changes,
 * and the page then scrolls back to the face. While the face is in view, a change in the done sets' height keeps it there.
 */
@Composable
fun ExercisePageScreen(
    workout: Workout,
    index: Int,
    names: Map<Long, String>,
    hr: HrDisplay,
    active: Boolean,
    actions: WorkoutActions,
    now: () -> Long = SystemClock::elapsedRealtime,
    guardFromStart: Boolean = false,
) {
    val page = workout.pages[index]
    val name = names[page.entry.exerciseId]?.takeIf { it.isNotEmpty() }
    val scroll = rememberScrollState()
    val done = workout.doneSets(index)
    val doneCount = done.size.takeIf { it > 0 }
    // Saved with the scroll position: a page the pager brings back keeps its place instead of opening anew.
    val opened = rememberSaveable { BooleanArray(1) }
    val anchor = remember { FaceAnchor(opened) }
    // The exercise's next set: a change (a set logged or deleted, here or on the phone) resets the page.
    val resting = workout.rest != null
    val nextSet = Triple(page.logged, page.open, resting)
    var selected by remember { mutableStateOf<Field?>(null) }
    LaunchedEffect(active, nextSet) { selected = null }
    // Log ignores taps until this elapsed time: the face may have changed under a finger aimed at Skip (the rest
    // ended, or the workout moved the pager here), and Log sits where Skip was. The first composition starts none.
    // Decided in the same composition that changes the face (an effect would leave one frame unguarded).
    val guardArmed = remember { BooleanArray(1) }
    val logGuardUntil = remember(active, nextSet) {
        // Also from a page's first frame when it is not yet the settled page (it is sliding in after the workout moved),
        // or when it is composed as an edit closes (the edit screen's buttons sat where Log is).
        val until = if (guardArmed[0] || !active || guardFromStart) now() + LOG_GUARD_MS else Long.MIN_VALUE
        guardArmed[0] = true
        until
    }
    // Skip's own guard: only from a page composed as an edit closes; Skip is never guarded otherwise.
    val skipGuardUntil = remember { if (guardFromStart) now() + LOG_GUARD_MS else Long.MIN_VALUE }
    // Bumped by every use of the selected row: restarts its release timer.
    var uses by remember { mutableIntStateOf(0) }
    // Bumped when Finish leaves the screen: disarms it.
    var finishGone by remember { mutableIntStateOf(0) }
    val crown = remember(selected) { CrownSteps() }
    var seen by remember { mutableStateOf(nextSet) }
    LaunchedEffect(nextSet) {
        if (seen != nextSet) {
            seen = nextSet
            scroll.scrollTo(anchor.height.coerceAtLeast(0))
        }
    }
    LaunchedEffect(selected, uses) {
        if (selected != null) {
            delay(SELECTION_RELEASE_MS)
            selected = null
        }
    }
    LaunchedEffect(scroll) {
        // A touch scroll releases the row; the crown never scrolls while a row is selected.
        scroll.interactionSource.interactions.filterIsInstance<DragInteraction.Start>().collect { selected = null }
    }
    val rows = AdjusterRows(
        page = page,
        selected = selected,
        onTapValue = { f ->
            if (selected == f) {
                selected = null
            } else {
                selected = f
                uses++
                actions.onAdjust(index, f, 0) // changes nothing; counts as activity, like tapping a field did in 0.1.2
            }
        },
        onStep = { f, steps ->
            actions.onAdjust(index, f, steps)
            if (selected == f) uses++
        },
    )
    val finishKey = Triple(active, nextSet, finishGone)
    val focus = remember { FocusRequester() }

    ScreenScaffold(scrollState = scroll, timeText = doneCount?.let { { HintTimeText(it) } }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val viewport = maxHeight
            val side = padding.calculateStartPadding(LocalLayoutDirection.current)
            val config = LocalConfiguration.current
            // As a RoundList's top: the first done set is inside the circle at the page's start.
            val band = roundBand(config.screenWidthDp, config.screenHeightDp, config.isScreenRound, side + ListTextInset)
            val doneTop = maxOf(padding.calculateTopPadding(), band?.top ?: 0.dp)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(PAGE_SCROLL_TAG)
                    .hierarchicalFocusGroup(active)
                    .requestFocusOnHierarchyActive()
                    .onPreRotaryScrollEvent { e ->
                        val f = selected ?: return@onPreRotaryScrollEvent false
                        val steps = crown.add(e.verticalScrollPixels)
                        if (steps != 0) {
                            actions.onAdjust(index, f, steps)
                            uses++
                        }
                        true
                    }
                    .rotaryScrollable(RotaryScrollableDefaults.behavior(scroll), focus)
                    .verticalScroll(scroll),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                DoneSets(done, page, side, doneTop, Modifier.keepFace(scroll, anchor)) { actions.onOpenEdit(index, it) }
                val timer = workout.rest
                if (timer != null) {
                    RestFace(workout, index, names, timer, hr, now, viewport, padding.calculateTopPadding(), skipGuardUntil, actions.onSkip)
                    Below(side, padding.calculateBottomPadding()) {
                        FinishWorkoutButton(workout.openCount, actions.onFinish, finishKey) { finishGone++ }
                    }
                } else if (page.open) {
                    var cut by remember { mutableStateOf(false) }
                    SetFace(workout, page, name, hr, viewport, padding.calculateTopPadding(), { if (active && now() >= logGuardUntil) actions.onLog(index) }) { cut = it }
                    Below(side, padding.calculateBottomPadding()) {
                        if (cut) Centered(name ?: "Exercise")
                        TargetLines(page)
                        rows.All()
                        AddSetButton { actions.onAddSet(index) }
                        FinishWorkoutButton(workout.openCount, actions.onFinish, finishKey) { finishGone++ }
                    }
                } else {
                    DoneFace(workout, page, name, hr, viewport, padding.calculateTopPadding())
                    Below(side, padding.calculateBottomPadding()) {
                        TargetLines(page)
                        AddSetButton { actions.onAddSet(index) }
                        FinishWorkoutButton(workout.openCount, actions.onFinish, finishKey) { finishGone++ }
                    }
                }
            }
        }
    }
}

/** The All-done page (§4.6): "All sets done", "Finish workout", "Add set". */
@Composable
fun AllDonePage(workout: Workout, active: Boolean, actions: WorkoutActions) =
    RoundList(Modifier.testTag(ALL_DONE_TAG).hierarchicalFocusGroup(active)) {
    item { ListHeader { Text("All sets done", textAlign = TextAlign.Center) } }
    // A lazy list disposes the button when it scrolls off, which disarms it too.
    item { FinishWorkoutButton(workout.openCount, actions.onFinish, active) }
    if (workout.pages.isNotEmpty()) item { AddSetButton { actions.onAddSet(workout.current) } } // the All-done page adds to the current exercise (§5.4)
}

/** The face: one screen tall, [content] centred under the scaffold's top padding, the dots at the bottom. */
@Composable
internal fun Face(tag: String, workout: Workout, height: Dp, top: Dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().height(height).testTag(tag).padding(top = top),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            content = content,
        )
        ProgressDots(workout, Modifier.padding(bottom = DOTS_BOTTOM))
    }
}

/** Dots this far above the bottom edge stay inside the circle at 192 dp. */
private val DOTS_BOTTOM = 8.dp

/**
 * The heart-rate line. "♥ not on wrist" and "♥ 112 · old" are wider than the chord of the circle this
 * near the top of the face, so the line keeps the face's side margins and wraps to a second line.
 */
@Composable
internal fun HeartRate(hr: HrDisplay) =
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Text(
            hrText(hr),
            modifier = Modifier.padding(horizontal = maxWidth * HR_SIDE).fillMaxWidth()
                .semantics { contentDescription = hrDescription(hr) },
            style = MaterialTheme.typography.labelLarge.trimmed(), color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }

/** The heart-rate line's side margin, as a share of the width. */
private const val HR_SIDE = 0.2f

@Composable
private fun FaceName(name: String?, onCut: (Boolean) -> Unit = {}) = FaceTitle(name ?: "Exercise", onCut)

/** [text] on one line, ellipsized; kept off the round sides near the top of the face. */
@Composable
internal fun FaceTitle(text: String, onCut: (Boolean) -> Unit = {}) = FaceLine(text, MaterialTheme.typography.titleSmall, onCut)

/** [text] in [style] on one line, ellipsized, with the face title's side margins. */
@Composable
internal fun FaceLine(text: String, style: TextStyle, onCut: (Boolean) -> Unit = {}) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = maxWidth * NAME_SIDE).fillMaxWidth(),
            style = style.trimmed(),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { onCut(it.hasVisualOverflow) },
        )
    }
}

/** The name's side margin, as a share of the width: its line fits the circle where the face puts it. */
private const val NAME_SIDE = 0.14f

@Composable
private fun SetFace(
    workout: Workout,
    page: ExercisePage,
    name: String?,
    hr: HrDisplay,
    height: Dp,
    top: Dp,
    onLog: () -> Unit,
    onCut: (Boolean) -> Unit,
) = Face(SET_FACE_TAG, workout, height, top) {
    HeartRate(hr)
    FaceName(name, onCut)
    Text(setCountText(page), style = MaterialTheme.typography.bodySmall.trimmed(), color = MaterialTheme.colorScheme.onSurfaceVariant)
    BigNumeral(bigNumber(page))
    Text(unitLine(page), style = MaterialTheme.typography.bodySmall.trimmed(), maxLines = 1)
    Button(
        onClick = onLog,
        modifier = Modifier.height(LOG_HEIGHT),
        icon = { Icon(painterResource(R.drawable.ic_check), contentDescription = null) },
        label = { Text("Log", maxLines = 1) },
    )
}

/**
 * The face's big number, at most at the default font size: it is display-sized already, and every dp it grew with the
 * font would be taken from Log or Skip on a 192 dp screen. The cap only saves space on API 30–33, where font scaling
 * is linear: from API 34 scaling is non-linear and a display-size numeral does not grow at 1.24 anyway (30 sp is
 * 30 dp there on wear36, API 36). Log and Skip being 37 dp, not 48, at 192 dp × 1.24 comes from the face's four small
 * text lines, which do grow (12 sp is 14.9 dp).
 */
@Composable
internal fun BigNumeral(text: String) {
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale.coerceAtMost(1f))) {
        Text(text, style = MaterialTheme.typography.numeralSmall.trimmed())
    }
}

/** A single line of the face without the leading above its first and below its last line, so the face's lines sit close. */
internal fun TextStyle.trimmed(): TextStyle =
    copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both))

/** The Log button's height: the 48 dp touch minimum, below Material's 52 dp so the face fits a 192 dp screen at the largest font. */
internal val LOG_HEIGHT = 48.dp

@Composable
private fun DoneFace(workout: Workout, page: ExercisePage, name: String?, hr: HrDisplay, height: Dp, top: Dp) =
    Face(DONE_FACE_TAG, workout, height, top) {
        HeartRate(hr)
        FaceName(name)
        Text("Done", style = MaterialTheme.typography.numeralSmall, color = MaterialTheme.colorScheme.primary)
        Text(setsLine(page.logged), style = MaterialTheme.typography.bodySmall)
    }

/**
 * Where the face starts in the page's column: the done sets' height, in px (-1 before the first measure). [opened]:
 * the page has been put on its face once (saved with the scroll position).
 */
private class FaceAnchor(val opened: BooleanArray) {
    var height = -1
}

/**
 * Measures the done sets and keeps the page on the face: at the first measure the page scrolls to the face, before
 * anything is drawn; later, while the face is in view (scrolled at least to its top), a change in the done sets'
 * height moves the scroll by as much, so the face stays put.
 */
private fun Modifier.keepFace(scroll: ScrollState, anchor: FaceAnchor): Modifier = layout { measurable, constraints ->
    val p = measurable.measure(constraints)
    val old = anchor.height
    if (!anchor.opened[0]) {
        anchor.opened[0] = true
        scroll.dispatchRawDelta((p.height - scroll.value).toFloat())
    } else if (old >= 0 && p.height != old && scroll.value >= old) {
        scroll.dispatchRawDelta((p.height - old).toFloat())
    }
    anchor.height = p.height
    layout(p.width, p.height) { p.place(0, 0) }
}

/**
 * The sets done so far ([done], oldest first), above the face, with a list's side padding and a round list's top
 * ([top]). A row the watch can edit on [page] is a button calling [onOpen] with its log id; any other is plain text.
 * Nothing (no height) without done sets.
 */
@Composable
private fun DoneSets(done: List<LogRow>, page: ExercisePage, side: Dp, top: Dp, modifier: Modifier, onOpen: (String) -> Unit) {
    val target = page.entry.target
    Column(
        modifier.fillMaxWidth().then(
            if (done.isEmpty()) Modifier else Modifier.testTag(DONE_SETS_TAG).padding(start = side, end = side, top = top, bottom = DONE_SETS_GAP),
        ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        done.forEachIndexed { i, log ->
            val n = i + 1
            val text = doneSetText(n, log, target)
            if (log.editableOn(target)) {
                FilledTonalButton(onClick = { onOpen(log.id) }, modifier = Modifier.fillMaxWidth().testTag(doneSetTag(n))) {
                    Text(text, Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
            } else {
                Box(Modifier.fillMaxWidth().testTag(doneSetTag(n))) { Centered(text) }
            }
        }
    }
}

/**
 * The page's time text with the hint "▲2" ([doneSetsHint] of [done] sets) curved ahead of the time: "▲2 · 10:54".
 * Described in words ([doneSetsDescription]) for screen readers and tests ([DONE_HINT_TAG]).
 */
@Composable
private fun HintTimeText(done: Int) = TimeText(
    modifier = Modifier.testTag(DONE_HINT_TAG).semantics { contentDescription = doneSetsDescription(done) },
) { time ->
    timeTextCurvedText(doneSetsHint(done))
    timeTextSeparator()
    timeTextCurvedText(time)
}

/** Between the last done set and the face. */
private val DONE_SETS_GAP = 4.dp

/** The part of the page below the face, with a list's side padding and room at the end to scroll clear of the edge. */
@Composable
private fun Below(side: Dp, bottom: Dp, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().padding(start = side, end = side, bottom = bottom),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(4.dp),
    content = content,
)

/** §4.2 item 2: the plan's target and the session's set count. */
@Composable
private fun TargetLines(page: ExercisePage) {
    Centered(targetLine(page.entry.target))
    Centered(setsLine(page.sets))
}

@Composable
private fun AddSetButton(onAddSet: () -> Unit) =
    Button(onClick = onAddSet, modifier = Modifier.fillMaxWidth()) { Text(ADD_SET) }

/**
 * "Finish workout" (§5.5): the first tap arms it ("2 not done · tap again" / "Tap again to finish", the count
 * following [openCount]), the second calls [onFinish]. A new [resetKey] disarms it. [onLeftScreen]: called when
 * the button scrolls wholly out of view (the caller then changes [resetKey]).
 */
@Composable
fun FinishWorkoutButton(openCount: Int, onFinish: () -> Unit, resetKey: Any?, onLeftScreen: (() -> Unit)? = null) {
    var armed by remember(resetKey) { mutableStateOf(false) }
    val shown = remember { BooleanArray(1) }
    var modifier = Modifier.fillMaxWidth().testTag(FINISH_BUTTON_TAG)
    if (onLeftScreen != null) {
        modifier = modifier.onGloballyPositioned { c ->
            val now = c.boundsInWindow().let { it.width > 0f && it.height > 0f }
            if (shown[0] && !now && armed) onLeftScreen()
            shown[0] = now
        }
    }
    FilledTonalButton(onClick = { if (armed) onFinish() else armed = true }, modifier = modifier) {
        Text(if (armed) finishConfirmLabel(openCount) else FINISH_WORKOUT, Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
    }
}

/** The weight, reps and RIR rows (§4.2 item 3). */
private class AdjusterRows(
    val page: ExercisePage,
    val selected: Field?,
    val onTapValue: (Field) -> Unit,
    val onStep: (Field, Int) -> Unit,
) {
    @Composable
    fun All() {
        val t = page.entry.target
        AdjusterRow(Field.WEIGHT, "${page.weight?.let(::fmt) ?: "–"} ${weightLabel(t.weightUnit)}")
        AdjusterRow(Field.REPS, "${page.reps?.let(::fmt) ?: "–"} ${repsLabel(t.repsUnit)}")
        AdjusterRow(Field.RIR, "RIR ${page.rir?.let(::fmt) ?: "–"}")
    }

    @Composable
    private fun AdjusterRow(field: Field, value: String) {
        val tag = adjusterTag(field)
        val on = selected == field
        val tonal = ButtonDefaults.filledTonalButtonColors()
        Row(
            Modifier.fillMaxWidth().testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            CompactButton(onClick = { onStep(field, -1) }, modifier = Modifier.testTag("$tag-minus").semantics { contentDescription = adjustDescription(field, -1) }, colors = tonal) { Text("−") }
            Box(Modifier.weight(1f).padding(horizontal = 2.dp), contentAlignment = Alignment.Center) {
                Text(
                    value,
                    modifier = Modifier
                        .testTag("$tag-value")
                        .background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(50))
                        .selectable(selected = on, onClick = { onTapValue(field) })
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
            CompactButton(onClick = { onStep(field, 1) }, modifier = Modifier.testTag("$tag-plus").semantics { contentDescription = adjustDescription(field, 1) }, colors = tonal) { Text("+") }
        }
    }
}
