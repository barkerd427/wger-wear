package io.github.barkerd427.wgerwear.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.addSet
import io.github.barkerd427.wgerwear.core.session.adjusted
import io.github.barkerd427.wgerwear.core.session.restEnded
import io.github.barkerd427.wgerwear.core.session.resting
import io.github.barkerd427.wgerwear.core.session.select
import io.github.barkerd427.wgerwear.core.session.startWorkout
import io.github.barkerd427.wgerwear.core.session.withLogs
import io.github.barkerd427.wgerwear.core.sync.LogRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import kotlin.math.abs

/** Spec §5.2 and §5.3 on the pager: swiping, what the watch does by itself, and what is reported as a swipe. */
@RunWith(AndroidJUnit4::class)
class WorkoutScreenTest {
    @get:Rule val compose = createComposeRule()

    private var w by mutableStateOf(workout(0, 0, 0))
    private var day: DayPlan = FIXTURE_DAY
    private val logs = mutableListOf<LogRow>()
    private val selects = mutableListOf<Int>()

    /** Times `onBack` ran, in tests that pass one. */
    private var backs = 0

    /** Pages named by Log, adjust and Add set, with the current exercise at that moment: in these tests the two agree. */
    private val named = mutableListOf<Pair<Int, Int>>()

    // As the view model: an action from a page other than the current exercise only makes it current.
    private val actions = WorkoutActions(
        onSelectPage = { selects += it; w = w.select(it) },
        onAdjust = { i, f, s ->
            named += i to w.current
            w = if (i != w.current) w.select(i) else w.adjusted(f, s)
        },
        onLog = { i ->
            named += i to w.current
            if (i != w.current) {
                w = w.select(i)
            } else {
                val p = w.pages[w.current]
                logs += LogRow("w-${logs.size}", p.entry.slotEntryId, p.entry.exerciseId, p.reps, p.weight, p.rir, Instant.EPOCH.plusSeconds(10_000L + logs.size))
                w = w.resting(RestTimer(120_000, 120, false)).withLogs(day, logs)
            }
        },
        onSkip = { w = w.restEnded() },
        onAddSet = { i ->
            named += i to w.current
            w = if (i != w.current) w.select(i) else w.addSet()
        },
    )

    @After
    fun everyActionNamedTheCurrentExercise() {
        assertEquals(named.map { it.second to it.second }, named)
    }

    /** [initial] in the pager; the log list starts as [initialLogs] ([fixtureLogs] of the initial workout). */
    private fun show(
        initial: Workout,
        initialLogs: List<LogRow> = initial.pages.let { ps -> fixtureLogs(*IntArray(ps.size) { ps[it].logged }) },
        plan: DayPlan = FIXTURE_DAY,
        back: Boolean = false,
    ) {
        w = initial
        day = plan
        logs.clear()
        logs += initialLogs
        val onBack: (() -> Unit)? = if (back) ({ backs++ }) else null
        compose.setContent { MaterialTheme { AppScaffold { WorkoutScreen(w, NAMES, HrDisplay.Fresh(112), actions, now = { 0L }, onBack = onBack) } } }
        compose.waitForIdle()
    }

    private fun drag(from: Float, to: Float) {
        compose.onNodeWithTag(WORKOUT_PAGER_TAG).performTouchInput {
            swipe(Offset(width * from, centerY), Offset(width * to, centerY))
        }
        compose.waitForIdle()
    }

    private fun swipeLeft() = drag(0.75f, 0.25f)

    private fun swipeRight() = drag(0.25f, 0.75f)

    private fun onPage(i: Int) = hasAnyAncestor(hasTestTag(workoutPageTag(i)))

    /** Page [i] fills the screen. */
    private fun assertOnPage(i: Int) = compose.onNodeWithTag(workoutPageTag(i)).assertIsDisplayed()

    private fun onSetFace(i: Int) = onPage(i) and hasAnyAncestor(hasTestTag(SET_FACE_TAG))

    private fun value(f: Field) = compose.onNodeWithTag("${adjusterTag(f)}-value")

    @Test
    fun swipingLeftMakesTheNextExerciseCurrent() {
        show(workout(1, 0, 0))
        swipeLeft()
        assertOnPage(1)
        compose.onNode(hasText("Seated cable row") and onSetFace(1)).assertIsDisplayed()
        compose.onNode(hasText("Set 1 / 3") and onSetFace(1)).assertIsDisplayed()
        assertEquals(listOf(1), selects)
        assertEquals(1, w.current)
    }

    @Test
    fun swipingBackKeepsTheLoggedSetsAndValues() {
        show(workout(1, 0, 0))
        val faceTopPx = compose.onNode(hasTestTag(DONE_SETS_TAG) and onPage(0)).fetchSemanticsNode().size.height.toFloat()
        assertTrue(faceTopPx > 0f)
        compose.onNode(hasTestTag("${adjusterTag(Field.WEIGHT)}-plus") and onPage(0)).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Set 2 / 3") and onSetFace(0)).performScrollTo()
        compose.waitForIdle()
        swipeLeft()
        assertOnPage(1)
        swipeRight()
        assertOnPage(0)
        compose.onNode(hasText("Set 2 / 3") and onSetFace(0)).assertIsDisplayed()
        compose.onNode(hasText("reps · 140 lb") and onSetFace(0)).assertIsDisplayed()
    }

    @Test
    fun thereIsNoWrapAround() {
        show(workout(0, 0, 0, current = 2))
        assertOnPage(2)
        swipeLeft()
        assertOnPage(2)
        compose.onNode(hasText("Overhead press") and onSetFace(2)).assertIsDisplayed()
        assertEquals(emptyList<Int>(), selects)
        assertEquals(2, w.current)
    }

    @Test
    fun theAllDonePageIsLastOnlyWhenNothingIsOpen() {
        show(workout(3, 3, 2, current = 2))
        swipeLeft()
        assertOnPage(2)
        compose.onAllNodesWithText("All sets done").assertCountEquals(0)
        w = workout(3, 3, 3, current = 2)
        compose.waitForIdle()
        swipeLeft()
        compose.onNodeWithTag(ALL_DONE_TAG).assertIsDisplayed()
        compose.onNode(hasText("All sets done")).assertIsDisplayed()
        assertEquals(3, selects.last())
        assertTrue(w.onAllDone)
    }

    @Test
    fun settlingOnAllDoneKeepsTheCurrentExercise() {
        show(workout(3, 3, 3, current = 2).select(3))
        compose.onNodeWithTag(ALL_DONE_TAG).assertIsDisplayed()
        swipeRight()
        assertOnPage(2)
        assertEquals(2, w.current)
        assertFalse(w.onAllDone)
        swipeLeft()
        assertEquals(2, w.current)
        assertTrue(w.onAllDone)
        compose.onNodeWithTag(ALL_DONE_TAG).assertIsDisplayed()
    }

    @Test
    fun aRestShowsOnEveryPage() {
        show(workout(0, 0, 0))
        compose.onNode(hasText("Log") and hasClickAction() and onPage(0)).performClick()
        compose.waitForIdle()
        swipeLeft()
        assertOnPage(1)
        compose.onNode(hasTestTag(REST_FACE_TAG) and onPage(1)).assertIsDisplayed()
        compose.onNode(hasText("Next: set 1 / 3") and onPage(1)).assertIsDisplayed()
        compose.onNode(hasText(SKIP) and hasClickAction() and onPage(1)).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Seated cable row") and onSetFace(1)).assertIsDisplayed()
        compose.onNode(hasText("Set 1 / 3") and onSetFace(1)).assertIsDisplayed()
    }

    @Test
    fun skippingOnADonePageGoesForward() {
        show(workout(0, 0, 3))
        compose.onNode(hasText("Log") and hasClickAction() and onPage(0)).performClick()
        compose.waitForIdle()
        swipeLeft()
        swipeLeft()
        assertOnPage(2)
        compose.onNode(hasText(SKIP) and hasClickAction() and onPage(2)).performClick()
        compose.waitForIdle()
        assertOnPage(0)
        compose.onNode(hasText("Bench press") and onSetFace(0)).assertIsDisplayed()
        compose.onAllNodesWithTag(REST_FACE_TAG).assertCountEquals(0)
        assertEquals(listOf(1, 2), selects)
    }

    @Test
    fun theWatchMovingByItselfIsNotReportedAsASwipe() {
        show(workout(2, 3, 0))
        assertOnPage(0)
        w = w.withLogs(FIXTURE_DAY, fixtureLogs(3, 3, 0))
        compose.waitForIdle()
        assertEquals(2, w.current)
        assertOnPage(2)
        compose.onNode(hasText("Overhead press") and onSetFace(2)).assertIsDisplayed()
        assertEquals(emptyList<Int>(), selects)
    }

    @Test
    fun theAllDonePageDisappearingMovesToTheCurrentExercise() {
        show(workout(3, 3, 3, current = 2).select(3))
        compose.onNodeWithTag(ALL_DONE_TAG).assertIsDisplayed()
        compose.onNode(hasText(ADD_SET) and hasAnyAncestor(hasTestTag(ALL_DONE_TAG))).performClick()
        compose.waitForIdle()
        assertOnPage(2)
        compose.onNode(hasText("Set 4 / 4") and onSetFace(2)).assertIsDisplayed()
        compose.onAllNodesWithText("All sets done").assertCountEquals(0)
        assertEquals(emptyList<Int>(), selects)
    }

    @Test
    fun swipingReleasesASelectedRowAndDisarmsFinish() {
        show(workout(1, 0, 0))
        value(Field.WEIGHT).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FINISH_BUTTON_TAG).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("3 not done · tap again")).assertExists()
        swipeLeft()
        assertOnPage(1)
        swipeRight()
        assertOnPage(0)
        value(Field.WEIGHT).assertIsNotSelected()
        compose.onNodeWithTag(FINISH_BUTTON_TAG).performScrollTo()
        compose.onNode(hasText(FINISH_WORKOUT) and onPage(0)).assertIsDisplayed()
    }

    @Test
    fun aDayWithoutEntriesShowsOnlyAllDone() {
        show(Workout(emptyList(), 0, onAllDone = true), emptyList())
        compose.onNode(hasText("All sets done")).assertIsDisplayed()
        swipeLeft()
        compose.onNode(hasText("All sets done")).assertIsDisplayed()
        swipeRight()
        compose.onNode(hasText("All sets done")).assertIsDisplayed()
        assertEquals(emptyList<Int>(), selects)
        assertTrue(w.onAllDone)
    }

    @Test
    fun aOneEntryDayHasOnePage() {
        val one = FIXTURE_DAY.copy(entries = FIXTURE_DAY.entries.take(1))
        show(startWorkout(one, emptyList()), emptyList(), one)
        swipeLeft()
        assertOnPage(0)
        compose.onNode(hasText("Bench press") and onSetFace(0)).assertIsDisplayed()
        assertEquals(emptyList<Int>(), selects)
        compose.onNode(hasTestTag(PROGRESS_DOTS_TAG) and onPage(0))
            .assertContentDescriptionEquals("Exercise 1 of 1: not started (current)")
    }

    /** A finger held on the pager when the watch moves by itself: the move still happens and nothing is reported. */
    @Test
    fun aMoveDuringAHeldTouchIsRetriedAndNotReported() {
        show(workout(3, 0, 0).resting(RestTimer(120_000, 120, false))) // resting on the done page 0
        assertOnPage(0)
        val pager = compose.onNodeWithTag(WORKOUT_PAGER_TAG)
        // Past the touch slop, so the pager is being dragged, but far from half a page.
        pager.performTouchInput { down(center); moveBy(Offset(-(viewConfiguration.touchSlop + 12f), 0f)) }
        compose.waitForIdle()
        w = w.restEnded() // the rest ends while the finger is down: the forward rule moves to page 1
        compose.waitForIdle()
        pager.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(1, w.current)
        assertOnPage(1)
        compose.onNode(hasText("Seated cable row") and onSetFace(1)).assertIsDisplayed()
        assertEquals(emptyList<Int>(), selects)
    }

    /** Where the pager is, in pages (its horizontal scroll position: 1.5 is half way from page 1 to page 2). */
    private fun position(): Float =
        compose.onNodeWithTag(WORKOUT_PAGER_TAG).fetchSemanticsNode().config[WorkoutPagerPosition]

    /** The pager rests exactly on page [i]: no part of a neighbour shows. */
    private fun assertRestingOn(i: Int) = assertEquals("the pager's position", i.toFloat(), position(), 0.001f)

    /** The workout moves to page 2 and, while the pager passes page 1, back to page 1: the pager ends exactly on page 1. */
    @Test
    fun aMoveRedirectedMidwayEndsExactlyOnTheNewPage() {
        show(workout(0, 0, 0))
        compose.mainClock.autoAdvance = false
        w = w.select(2) // the workout's own move (not the wearer's)
        var at = 0f
        for (frame in 0 until 300) {
            compose.mainClock.advanceTimeByFrame()
            at = position()
            if (at > 0.6f && at < 1.4f && abs(at - 1f) > 0.02f) break
        }
        assertTrue("the pager passes page 1 ($at)", at > 0.6f && at < 1.4f && abs(at - 1f) > 0.02f)
        w = w.select(1)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertRestingOn(1)
        assertEquals(1, w.current)
        assertEquals(emptyList<Int>(), selects)
    }

    /** A released fling toward page 1 while the workout moves to page 2: the pager ends on page 2, nothing is reported. */
    @Test
    fun aFlingOvertakenByTheWorkoutEndsOnTheWorkoutsPage() {
        show(workout(0, 0, 0))
        val pager = compose.onNodeWithTag(WORKOUT_PAGER_TAG)
        pager.performTouchInput {
            down(center)
            val step = (viewConfiguration.touchSlop + 40f) / 4
            repeat(4) { moveBy(Offset(-step, 0f), delayMillis = 8) }
        }
        compose.mainClock.autoAdvance = false
        pager.performTouchInput { up() }
        var at = 0f
        for (frame in 0 until 3) {
            compose.mainClock.advanceTimeByFrame()
            at = position()
        }
        assertTrue("the fling runs ($at)", at > 0.02f && at < 0.98f)
        w = w.select(2) // the workout's own move, mid-fling
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertRestingOn(2)
        assertEquals(2, w.current)
        assertEquals(emptyList<Int>(), selects)
    }

    /** A short, fast flick that flings to the next page is reported once, with that page. */
    @Test
    fun aQuickFlickIsReported() {
        show(workout(1, 0, 0))
        compose.onNodeWithTag(WORKOUT_PAGER_TAG).performTouchInput {
            // 8 px past the touch slop in 8 ms: the pager barely moves before the fling takes it to page 1 (on wear36,
            // 5 px or less does not fling at all).
            down(center)
            val step = (viewConfiguration.touchSlop + 8f) / 4
            repeat(4) { moveBy(Offset(-step, 0f), delayMillis = 2) }
            up()
        }
        compose.waitForIdle()
        assertOnPage(1)
        assertEquals(listOf(1), selects)
        assertEquals(1, w.current)
    }

    /** §5.2: a right swipe on the first page, resting, is back, once; the pager stays on that page. */
    @Test
    fun aRightSwipeOnTheRestingFirstPageIsBackOnce() {
        show(workout(1, 0, 0), back = true)
        drag(0.5f, 0.95f)
        assertEquals(1, backs)
        assertRestingOn(0)
        assertEquals(emptyList<Int>(), selects)
    }

    /** On the first page a mostly vertical diagonal and a swipe left are not back; the swipe left goes to page 1. */
    @Test
    fun aMostlyVerticalSwipeOrASwipeLeftOnTheFirstPageIsNotBack() {
        show(workout(1, 0, 0), back = true)
        compose.onNodeWithTag(WORKOUT_PAGER_TAG).performTouchInput {
            swipe(Offset(width * 0.4f, height * 0.75f), Offset(width * 0.65f, height * 0.25f))
        }
        compose.waitForIdle()
        assertEquals(0, backs)
        assertRestingOn(0)
        swipeLeft()
        assertEquals(0, backs)
        assertOnPage(1)
        assertEquals(listOf(1), selects)
    }

    /** A right swipe while the pager is still leaving the first page (under half way) stops the move; it is not back. */
    @Test
    fun aRightSwipeWhileThePagerLeavesTheFirstPageIsNotBack() {
        show(workout(0, 0, 0), back = true)
        compose.mainClock.autoAdvance = false
        w = w.select(1) // the workout's own move off page 0
        var at = 0f
        for (frame in 0 until 300) {
            compose.mainClock.advanceTimeByFrame()
            at = position()
            if (at > 0.02f) break
        }
        assertTrue("the pager is leaving page 0 ($at)", at > 0.02f && at < 0.5f)
        compose.onNodeWithTag(WORKOUT_PAGER_TAG).performTouchInput {
            swipe(Offset(width * 0.5f, centerY), Offset(width * 0.95f, centerY))
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("back", 0, backs)
        assertEquals(1, w.current)
    }

    /**
     * Accessibility (TalkBack's page actions): a page change without a drag is the wearer's, reported once, and the
     * pager stays on it.
     */
    @Test
    fun aPageChangeWithoutADragIsReportedAndKept() {
        show(workout(1, 0, 0))
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.PageRight)).performSemanticsAction(SemanticsActions.PageRight)
        compose.waitForIdle()
        assertRestingOn(1)
        assertEquals(listOf(1), selects)
        assertEquals(1, w.current)
        compose.onNode(hasText("Seated cable row") and onSetFace(1)).assertIsDisplayed()
    }
}
