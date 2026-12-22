package io.github.barkerd427.wgerwear.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.restEnded
import io.github.barkerd427.wgerwear.core.session.resting
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.unit.dp
import io.github.barkerd427.wgerwear.clipping.DEVICE_FRAME_TAG
import io.github.barkerd427.wgerwear.clipping.DeviceFrame
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import io.github.barkerd427.wgerwear.clipping.LARGEST_FONT_SCALE
import io.github.barkerd427.wgerwear.clipping.SMALL_ROUND
import io.github.barkerd427.wgerwear.clipping.clippedLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Spec §4.3 and §5.3 on the rest face of the exercise page. */
@RunWith(AndroidJUnit4::class)
class RestFaceTest {
    @get:Rule val compose = createComposeRule()

    private var w by mutableStateOf(workout(2, 0, 0))
    private var fake = 0L
    private var skips = 0
    private var finishes = 0
    private val actions = WorkoutActions(onSkip = { skips++ }, onFinish = { finishes++ })

    private fun show(initial: Workout, page: Int = initial.current) {
        w = initial
        compose.setContent {
            MaterialTheme { AppScaffold { ExercisePageScreen(w, page, NAMES, HrDisplay.Fresh(112), true, actions, now = { fake }) } }
        }
    }

    private fun timer(ms: Long = 120_000, s: Int = 120, defaulted: Boolean = false) = RestTimer(ms, s, defaulted)

    private fun text(t: String) = compose.onNodeWithText(t)

    private fun page() = compose.onNodeWithTag(PAGE_SCROLL_TAG)

    private fun scrollY(): Float = page().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** Where the face starts in the page's column: the done-sets block's height in px, 0 without it. */
    private fun faceTopPx(): Float =
        compose.onAllNodesWithTag(DONE_SETS_TAG).fetchSemanticsNodes().firstOrNull()?.size?.height?.toFloat() ?: 0f

    private fun scrollToEnd() {
        page().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.waitForIdle()
    }

    @Test
    fun theRestFaceShowsItsFiveElements() {
        show(workout(2, 0, 0).resting(timer()))
        compose.onNodeWithTag(REST_FACE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(REST_RING_TAG).assertIsDisplayed()
        listOf("♥ 112", "Rest", "2:00", "Next: set 3 / 3", "10 × 135 lb", SKIP).forEach { text(it).assertIsDisplayed() }
        compose.onNodeWithTag(PROGRESS_DOTS_TAG).assertIsDisplayed()
        text(FINISH_WORKOUT).assertIsNotDisplayed()
    }

    @Test
    fun theDefaultRestSaysSo() {
        show(workout(2, 0, 0).resting(timer(90_000, 90, true)))
        text("Rest (default)").assertIsDisplayed()
        text("1:30").assertIsDisplayed()
        compose.onAllNodes(hasText("no rest in the plan", substring = true)).assertCountEquals(0)
    }

    @Test
    fun theCountdownFollowsTheClock() {
        show(workout(2, 0, 0).resting(timer()))
        text("2:00").assertIsDisplayed()
        fake = 1_000
        compose.mainClock.advanceTimeBy(500)
        text("1:59").assertIsDisplayed()
    }

    @Test
    fun aDonePageNamesTheNextExercise() {
        show(workout(3, 0, 0).resting(timer()), page = 0)
        text("Seated cable row").assertIsDisplayed()
        text("set 1 / 3 · 12 × 90 lb").assertIsDisplayed()
    }

    @Test
    fun nothingOpenSaysFinish() {
        show(workout(3, 3, 3).resting(timer()), page = 0)
        text("Next: finish").assertIsDisplayed()
    }

    @Test
    fun skipCallsOnSkip() {
        show(workout(2, 0, 0).resting(timer()))
        text(SKIP).performClick()
        assertEquals(1, skips)
    }

    @Test
    fun aRestOffersNoLogAddSetOrAdjusters() {
        show(workout(2, 0, 0).resting(timer()))
        scrollToEnd()
        compose.onNodeWithTag(FINISH_BUTTON_TAG).assertIsDisplayed()
        text(FINISH_WORKOUT).assertIsDisplayed()
        compose.onAllNodesWithText("Log").assertCountEquals(0)
        compose.onAllNodesWithText(ADD_SET).assertCountEquals(0)
        compose.onAllNodesWithTag(adjusterTag(Field.WEIGHT)).assertCountEquals(0)
        compose.onAllNodes(hasText("Target", substring = true)).assertCountEquals(0)
    }

    @Test
    fun finishDuringARestTakesTwoTaps() {
        show(workout(2, 0, 0).resting(timer()))
        scrollToEnd()
        compose.onNodeWithTag(FINISH_BUTTON_TAG).performClick()
        text("3 not done · tap again").assertIsDisplayed()
        assertEquals(0, finishes)
        compose.onNodeWithTag(FINISH_BUTTON_TAG).performClick()
        assertEquals(1, finishes)
    }

    @Test
    fun finishDisarmsWhenTheRestEnds() {
        show(workout(2, 0, 0).resting(timer()))
        scrollToEnd()
        compose.onNodeWithTag(FINISH_BUTTON_TAG).performClick()
        text("3 not done · tap again").assertExists()
        w = w.restEnded()
        compose.waitForIdle()
        compose.onNodeWithTag(FINISH_BUTTON_TAG).performScrollTo()
        text(FINISH_WORKOUT).assertIsDisplayed()
    }

    @Test
    fun theRestStartReturnsToTheFace() {
        show(workout(2, 0, 0))
        assertTrue(faceTopPx() > 0f)
        compose.onNodeWithTag("${adjusterTag(Field.REPS)}-value").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(scrollY() > faceTopPx())
        w = w.resting(timer())
        compose.waitForIdle()
        compose.onNodeWithTag(REST_FACE_TAG).assertIsDisplayed()
        assertEquals(faceTopPx(), scrollY(), 0.5f)
        w = w.restEnded()
        compose.waitForIdle()
        // the exercise's next set is unchanged here (nothing was logged): nothing is selected
        compose.onNodeWithTag("${adjusterTag(Field.REPS)}-value").performScrollTo()
        compose.onNodeWithTag("${adjusterTag(Field.REPS)}-value").assertIsNotSelected()
    }

    private fun showSmallLargest(initial: Workout, names: Map<Long, String> = NAMES) {
        w = initial
        compose.setContent { DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { ExercisePageScreen(w, w.current, names, HrDisplay.Fresh(112), true, actions, now = { fake }) } }
    }

    @Test
    fun theSkipButtonKeepsItsLabelAtTheLargestFont() {
        showSmallLargest(workout(2, 0, 0).resting(timer()))
        compose.assertLabelInsideButton(SKIP, FACE_BUTTON_FLOOR_SMALL_LARGEST)
    }

    @Test
    fun aLongNextLineIsEllipsizedInsideTheFaceTitlesMargins() {
        showSmallLargest(restLongWorkout(), restLongNames)
        val frame = compose.onNodeWithTag(DEVICE_FRAME_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val second = compose.onNode(hasText(REST_LONG_SECOND) and hasAnyAncestor(hasTestTag(REST_FACE_TAG)), useUnmergedTree = true)
        val b = second.getUnclippedBoundsInRoot()
        // The name's margins: 14 % of the width each side (as the face's first line).
        val margin = (frame.right - frame.left) * 0.14f - 1.dp
        assertTrue("$b within the margins of $frame", b.left >= frame.left + margin && b.right <= frame.right - margin)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        second.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val layout = layouts.single()
        assertTrue("ellipsized", layout.isLineEllipsized(0))
        assertEquals(emptyList<String>(), clippedLines(compose, under = hasTestTag(REST_FACE_TAG)))
    }

    @Test
    fun theRingSaysHowMuchRestIsLeft() {
        show(workout(2, 0, 0).resting(timer()))
        compose.onNodeWithTag(REST_RING_TAG).assertRangeInfoEquals(ProgressBarRangeInfo(1f, 0f..1f))
        fake = 60_000
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag(REST_RING_TAG).assertRangeInfoEquals(ProgressBarRangeInfo(0.5f, 0f..1f))
    }
}
