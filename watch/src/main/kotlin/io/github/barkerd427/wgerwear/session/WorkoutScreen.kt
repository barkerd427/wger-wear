package io.github.barkerd427.wgerwear.session

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.wear.compose.foundation.GestureInclusion
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.PagerDefaults
import androidx.wear.compose.foundation.pager.PagerState
import androidx.wear.compose.foundation.pager.rememberPagerState
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.Workout
import kotlin.math.abs
import kotlinx.coroutines.flow.collectLatest

const val WORKOUT_PAGER_TAG = "workout-pager"

/** Where the pager is, in pages (1.5: half way from page 1 to page 2); for tests, which cannot read the pager's state. */
internal val WorkoutPagerPosition = SemanticsPropertyKey<Float>("WorkoutPagerPosition")
private var SemanticsPropertyReceiver.pagerPosition by WorkoutPagerPosition

/** Page [index] of the pager: "workout-page-<index>" (the All-done page is index pages.size). */
internal fun workoutPageTag(index: Int): String = "workout-page-$index"

/**
 * The strength session: one page per exercise and, while [Workout.hasAllDonePage], the All-done page last.
 * The pager follows the workout (current exercise, All-done page) and reports the wearer's page changes through
 * [WorkoutActions.onSelectPage]: swipes, and moves made without a drag (TalkBack's scroll and page actions). A move
 * the watch makes by itself is never reported.
 *
 * [onBack] (§5.2): a swipe right on the first page while the pager rests on it, or one that starts in the left edge
 * zone on any page. [guardFromStart]: see [ExercisePageScreen].
 */
@Composable
fun WorkoutScreen(
    workout: Workout,
    names: Map<Long, String>,
    hr: HrDisplay,
    actions: WorkoutActions,
    now: () -> Long = SystemClock::elapsedRealtime,
    onBack: (() -> Unit)? = null,
    /** The first composition after an edit: the pages composed now arm their Log and Skip guards from the start. */
    guardFromStart: Boolean = false,
) {
    val exercises = workout.pages.size
    val pageCount = exercises + if (workout.hasAllDonePage) 1 else 0
    val target = if (workout.onAllDone) exercises else workout.current
    val state = rememberPagerState(initialPage = target) { pageCount }
    val latestTarget by rememberUpdatedState(target)
    val latestActions by rememberUpdatedState(actions)
    val latestOnBack by rememberUpdatedState(onBack)

    // The wearer's drags: the page a drag started on, until the settle it led to is decided (NO_DRAG otherwise), and
    // whether a finger is dragging the pager right now.
    val drag = remember { DragTrack() }
    // Bumped when a settle left the pager off the workout's page after the watch's own move was cut short: it runs again.
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(state) {
        state.interactionSource.interactions.collect {
            when (it) {
                is DragInteraction.Start -> {
                    drag.startPage = state.currentPage
                    drag.down = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> drag.down = false
            }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress || drag.down }.collectLatest { busy ->
            if (busy) return@collectLatest
            // Between a drag and its fling the pager can be still for a moment: decide only once it stays still
            // (the fling starting cancels this wait).
            repeat(SETTLE_FRAMES) { withFrameNanos { } }
            if (state.isScrollInProgress) return@collectLatest
            val resting = abs(state.currentPageOffsetFraction) <= SETTLED_FRACTION
            if (drag.startPage == NO_DRAG) {
                // A stop no drag claims. Off the workout's page after the watch's own move was cut short: move again.
                // Otherwise the move was made without a drag (TalkBack's page actions): the wearer's, reported.
                val page = state.settledPage
                val off = page != latestTarget || !resting
                if (!off || latestTarget !in 0 until state.pageCount) {
                    drag.ownMove = false
                } else if (drag.ownMove || !resting || page >= state.pageCount) {
                    retry++
                } else {
                    latestActions.onSelectPage(page)
                }
                return@collectLatest
            }
            if (!resting) return@collectLatest
            val start = drag.startPage
            drag.startPage = NO_DRAG
            drag.ownMove = false
            val page = state.settledPage
            when {
                page == latestTarget || page >= state.pageCount -> Unit
                page != start -> latestActions.onSelectPage(page)
                // Back where the drag started, off the workout's page: a move of the watch's own was cut short.
                else -> retry++
            }
        }
    }
    // The workout moved (a rest ended, the forward rule, the All-done page came or went): follow it.
    LaunchedEffect(target, pageCount, retry) {
        // A restart cancels the previous own move; this run decides afresh (else a move cancelled before its first
        // frame would leave the flag set and the next drag-less page change would be snapped back).
        // A drag-less page action that cuts short an own move still in flight is retried: the watch's move wins.
        drag.ownMove = false
        // A drag already released never claims this move as a swipe; one still under the finger is decided at its settle.
        if (!drag.down) drag.startPage = NO_DRAG
        // A move cut short part way (between pages) is finished too.
        val off = state.currentPage != target || state.currentPageOffsetFraction != 0f
        if (target in 0 until pageCount && off) {
            // Set until the move ends: still set at a settle, the move was cut short (a touch, a fling, a new target).
            drag.ownMove = true
            state.animateScrollToPage(target)
            drag.ownMove = false
        }
    }

    HorizontalPager(
        state = state,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(state) { swipeBack({ state.restsOnFirstPage() }) { latestOnBack } }
            .testTag(WORKOUT_PAGER_TAG)
            .semantics { pagerPosition = state.currentPage + state.currentPageOffsetFraction },
        gestureInclusion = LeftEdgeToBack,
        key = { i -> if (i < exercises) workout.pages[i].entry.slotEntryId else ALL_DONE_KEY },
    ) { i ->
        val active = state.settledPage == i
        Box(Modifier.fillMaxSize().testTag(workoutPageTag(i))) {
            if (i < exercises) {
                ExercisePageScreen(workout, i, names, hr, active, actions, now, guardFromStart)
            } else {
                AllDonePage(workout, active, actions)
            }
        }
    }
}

/**
 * Back (§5.2): a swipe that starts in the screen's left edge zone is never the pager's, on any page ([swipeBack] takes
 * it). (The library's default leaves the edge only on the first page.)
 */
private object LeftEdgeToBack : GestureInclusion {
    override fun ignoreGestureStart(offset: Offset, layoutCoordinates: LayoutCoordinates): Boolean {
        val x = layoutCoordinates.localToScreen(offset).x
        val width = layoutCoordinates.findRootCoordinates().size.width
        return x <= width * PagerDefaults.LeftEdgeZoneFraction
    }
}

/**
 * The pager rests on the first page: settled there, not moving, no part of page 1 showing. (`currentPage` stays 0
 * until a move off page 0 is half way, so it cannot tell.)
 */
private fun PagerState.restsOnFirstPage(): Boolean =
    settledPage == 0 && !isScrollInProgress && abs(currentPageOffsetFraction) < SETTLED_FRACTION

/**
 * Back (§5.2): a drag that starts while the pager rests on the first page ([firstPage], read when the finger goes
 * down), or in the left edge zone ([PagerDefaults.LeftEdgeZoneFraction] of the width) on any page, and leaves the
 * touch slop to the right (more sideways than up or down). It is taken from the pager before the pager sees it (on
 * the first page the pager would only overscroll; the edge zone is not the pager's, see [LeftEdgeToBack]) and
 * [onBack] runs once. Any other drag is left alone: one that starts while the pager moves off the first page stops or
 * reverses that move.
 */
internal suspend fun PointerInputScope.swipeBack(firstPage: () -> Boolean, onBack: () -> (() -> Unit)?) =
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val edge = down.position.x <= size.width * PagerDefaults.LeftEdgeZoneFraction
        if ((!edge && !firstPage()) || onBack() == null) return@awaitEachGesture
        val slop = viewConfiguration.touchSlop
        var total = Offset.Zero
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (!change.pressed || change.isConsumed) return@awaitEachGesture
            total += change.positionChange()
            if (abs(total.x) <= slop && abs(total.y) <= slop) continue
            if (total.x <= slop || abs(total.y) >= abs(total.x)) return@awaitEachGesture
            change.consume()
            onBack()?.invoke()
            break
        }
        // The rest of this drag is back's too.
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
            change.consume()
            if (!change.pressed) break
        }
    }

/** The wearer's drag of the pager, and the watch's own move (see [WorkoutScreen]). */
private class DragTrack {
    var startPage = NO_DRAG
    var down by mutableStateOf(false)

    /** The watch's own move to the workout's page started and has not ended (it runs, or it was cut short). */
    var ownMove = false
}

private const val NO_DRAG = -1

/** Frames the pager stays still before a drag's settle is decided. */
private const val SETTLE_FRAMES = 2

/** A pager this close to a page (a share of the page width) is resting on it. */
private const val SETTLED_FRACTION = 0.01f

private const val ALL_DONE_KEY = "all-done"
