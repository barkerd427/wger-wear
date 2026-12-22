package io.github.barkerd427.wgerwear.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import io.github.barkerd427.wgerwear.clipping.DEVICE_FRAME_TAG
import io.github.barkerd427.wgerwear.clipping.DeviceFrame
import io.github.barkerd427.wgerwear.clipping.LARGEST_FONT_SCALE
import io.github.barkerd427.wgerwear.clipping.SMALL_ROUND
import io.github.barkerd427.wgerwear.clipping.clippedLines
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.Field.REPS
import io.github.barkerd427.wgerwear.core.session.Field.RIR
import io.github.barkerd427.wgerwear.core.session.Field.WEIGHT
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.restEnded
import io.github.barkerd427.wgerwear.core.session.resting
import io.github.barkerd427.wgerwear.core.session.select
import io.github.barkerd427.wgerwear.core.session.withLogs
import io.github.barkerd427.wgerwear.core.session.startWorkout
import io.github.barkerd427.wgerwear.core.sync.LogRow
import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Spec §4.1, §4.2, §4.4, §4.5, §4.6 (All done) and §5.5 on the exercise page, its dots and the All-done page. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ExercisePageTest {
    @get:Rule val compose = createComposeRule()

    private var w by mutableStateOf(workout(0, 0, 0))
    private var names by mutableStateOf(NAMES)
    private var hr by mutableStateOf<HrDisplay>(HrDisplay.Fresh(112))
    private var active by mutableStateOf(true)

    /** The elapsed clock the page measures its Log guard on. */
    private var clock = 0L

    private val adjusts = mutableListOf<Pair<Field, Int>>()
    private var logs = 0
    private var addSets = 0
    private var finishes = 0

    /** The page every Log, adjust and Add set named; each must be the page shown ([shownPage]). */
    private val named = mutableListOf<Int>()
    private val actions = WorkoutActions(
        onAdjust = { i, f, n -> named += i; adjusts += f to n },
        onLog = { i -> named += i; logs++ },
        onAddSet = { i -> named += i; addSets++ },
        onFinish = { finishes++ },
        onOpenEdit = { i, id -> named += i; edits += i to id },
    )

    /** Every onOpenEdit: the page and the log id. */
    private val edits = mutableListOf<Pair<Int, String>>()

    /** The page shown: the current exercise's unless set. */
    private var page by mutableStateOf<Int?>(null)
    private val shownPage get() = page ?: w.current

    @Composable
    private fun Page() = ExercisePageScreen(w, shownPage, names, hr, active, actions, now = { clock })

    @After
    fun everyActionNamedThePageShown() {
        assertEquals(List(named.size) { shownPage }, named)
    }

    /** The page of [initial]'s current exercise in the app's theme and scaffold. */
    private fun show(initial: Workout) {
        w = initial
        compose.setContent { MaterialTheme { AppScaffold { Page() } } }
    }

    /** The same on a 192 dp round screen at the largest font. */
    private fun showSmallLargest(initial: Workout) {
        w = initial
        compose.setContent { DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { Page() } }
    }

    private fun page() = compose.onNodeWithTag(PAGE_SCROLL_TAG)

    private fun scrollY(): Float = page().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** Where the face starts in the page's column: the done-sets block's height in px, 0 without it. */
    private fun faceTopPx(): Float =
        compose.onAllNodesWithTag(DONE_SETS_TAG).fetchSemanticsNodes().firstOrNull()?.size?.height?.toFloat() ?: 0f

    /** The row reading [t] is listed and cannot be tapped. */
    private fun assertReadOnly(t: String) {
        compose.onNodeWithText(t).assertExists().assert(!hasClickAction())
        compose.onAllNodes(hasText(t) and hasClickAction()).assertCountEquals(0)
    }

    private fun crown(detents: Int) = page().performRotaryScrollInput { rotateToScrollVertically(detents * CROWN_DETENT_PX) }

    private fun scrollBy(px: Float) {
        page().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, px) }
        compose.waitForIdle()
    }

    private fun scrollToTop() = scrollBy(-100_000f)

    private fun scrollToEnd() = scrollBy(100_000f)

    private fun value(f: Field) = compose.onNodeWithTag("${adjusterTag(f)}-value")

    private fun select(f: Field) {
        value(f).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun top(n: SemanticsNodeInteraction): Dp = n.getUnclippedBoundsInRoot().top

    private fun text(t: String) = compose.onNodeWithText(t)

    private fun logButton() = compose.onNode(hasText("Log") and hasClickAction())

    private fun finishButton() = compose.onNodeWithTag(FINISH_BUTTON_TAG)

    private fun assertInOrder(vararg nodes: SemanticsNodeInteraction) {
        val tops = nodes.map { top(it) }
        assertEquals(tops.sorted(), tops)
        assertEquals("distinct rows", tops.size, tops.toSet().size)
    }

    @Test
    fun theSetFaceShowsItsSixElements() {
        show(workout(3, 1, 0, current = 1))
        val face = listOf(
            text("♥ 112"), text("Seated cable row"), text("Set 2 / 3"), text("12"), text("reps · 90 lb"), logButton(),
            compose.onNodeWithTag(PROGRESS_DOTS_TAG),
        )
        face.forEach { it.assertIsDisplayed() }
        assertInOrder(*face.toTypedArray())
        text(FINISH_WORKOUT).assertIsNotDisplayed()
        text(ADD_SET).assertIsNotDisplayed()
        val targets = compose.onAllNodesWithText("Target", substring = true).fetchSemanticsNodes()
        assertTrue(targets.isNotEmpty())
        for (i in targets.indices) compose.onAllNodesWithText("Target", substring = true)[i].assertIsNotDisplayed()
    }

    @Test
    fun heartRateDashAndOff() {
        hr = HrDisplay.Waiting
        show(workout(3, 1, 0, current = 1))
        text("♥ –").assertIsDisplayed()
        hr = HrDisplay.Off
        text("♥ off").assertIsDisplayed()
        compose.onAllNodesWithText("Heart rate off").assertCountEquals(0)
    }

    @Test
    fun anUnknownNameShowsExercise() {
        names = emptyMap()
        show(workout(3, 1, 0, current = 1))
        text("Exercise").assertIsDisplayed()
        names = mapOf(1002L to "")
        text("Exercise").assertIsDisplayed()
    }

    @Test
    fun aSetWithoutWeightOrRepsShowsTheDash() {
        val base = workout(0, 0, 0)
        show(base.copy(pages = base.pages.toMutableList().also { it[0] = it[0].copy(reps = null, weight = null) }))
        text("–").assertIsDisplayed()
        text("reps").assertIsDisplayed()
    }

    @Test
    fun logCallsOnLog() {
        show(workout(3, 1, 0, current = 1))
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(1, logs)
    }

    /** A page that is not the current exercise (the workout moved while it was shown): its Log names it. */
    @Test
    fun logOnAPageThatIsNotCurrentNamesThatPage() {
        page = 2
        show(workout(0, 0, 0, current = 0))
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(listOf(2), named)
    }

    /** The plan's max weight is never shown: no cap line on the face or below it (as in 0.1.2). */
    @Test
    fun noCapLineEvenWithMaxWeight() {
        val base = workout(0, 0, 0)
        val p = base.pages[0]
        show(base.copy(pages = base.pages.toMutableList().also { it[0] = p.copy(entry = p.entry.copy(target = p.entry.target.copy(maxWeight = 140.0))) }))
        text("Target 10 reps · 135 lb · RIR 2").performScrollTo()
        compose.onAllNodesWithText("Cap", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("140", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("max", substring = true, ignoreCase = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun scrollingDownShowsTheRestOfThePageInOrder() {
        show(workout(3, 1, 0, current = 1))
        text(FINISH_WORKOUT).performScrollTo()
        assertInOrder(
            text("Target 12 reps · 90 lb · RIR 2"), text("3 sets"),
            compose.onNodeWithTag(adjusterTag(WEIGHT)), compose.onNodeWithTag(adjusterTag(REPS)), compose.onNodeWithTag(adjusterTag(RIR)),
            text(ADD_SET), text(FINISH_WORKOUT),
        )
        value(WEIGHT).assertTextEquals("90 lb")
        value(REPS).assertTextEquals("12 reps")
        value(RIR).assertTextEquals("RIR 2")
    }

    @Test
    fun theFullNameIsBelowOnlyWhenTheFaceCutIt() {
        names = NAMES + (1002L to LONG_NAME)
        show(workout(3, 1, 0, current = 1))
        val both = compose.onAllNodesWithText(LONG_NAME)
        both.assertCountEquals(2)
        val (face, full) = listOf(both[0], both[1]).sortedBy { top(it) }
        assertTrue(top(full) > top(face))
        val layouts = mutableListOf<TextLayoutResult>()
        full.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertFalse("the full name is not cut", layouts.single().hasVisualOverflow)
        names = NAMES
        compose.onAllNodesWithText("Seated cable row").assertCountEquals(1)
    }

    @Test
    fun theCrownScrollsThePage() {
        show(workout(3, 1, 0, current = 1))
        assertTrue(faceTopPx() > 0f)
        crown(3)
        compose.waitForIdle()
        assertTrue(scrollY() > faceTopPx())
        assertEquals(emptyList<Pair<Field, Int>>(), adjusts)
    }

    @Test
    fun theCrownAdjustsASelectedRow() {
        show(workout(3, 1, 0, current = 1))
        select(WEIGHT)
        val y = scrollY()
        crown(1)
        crown(-2)
        compose.waitForIdle()
        value(WEIGHT).assertIsSelected()
        assertEquals(listOf(WEIGHT to 0, WEIGHT to 1, WEIGHT to -2), adjusts)
        assertEquals(y, scrollY())
    }

    @Test
    fun aSelectedRowReleasesAfterFiveSeconds() {
        show(workout(3, 1, 0, current = 1))
        select(REPS)
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(4_900)
        crown(1)
        compose.mainClock.advanceTimeBy(4_900)
        value(REPS).assertIsSelected()
        assertEquals(listOf(REPS to 0, REPS to 1), adjusts)
        compose.mainClock.advanceTimeBy(200)
        value(REPS).assertIsNotSelected()
        val y = scrollY()
        crown(1)
        compose.mainClock.advanceTimeBy(1_000)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(listOf(REPS to 0, REPS to 1), adjusts)
        assertTrue(scrollY() > y)
        value(REPS).assertIsNotSelected()
    }

    @Test
    fun tappingTheValueAgainOrAnotherRowChangesTheSelection() {
        show(workout(3, 1, 0, current = 1))
        select(WEIGHT)
        select(WEIGHT)
        listOf(WEIGHT, REPS, RIR).forEach { value(it).assertIsNotSelected() }
        select(WEIGHT)
        select(REPS)
        value(REPS).assertIsSelected()
        value(WEIGHT).assertIsNotSelected()
        value(RIR).assertIsNotSelected()
    }

    @Test
    fun aTouchScrollReleasesTheRow() {
        show(workout(3, 1, 0, current = 1))
        select(WEIGHT)
        page().performTouchInput { swipeUp() }
        compose.waitForIdle()
        value(WEIGHT).assertIsNotSelected()
    }

    @Test
    fun aTouchScrollReleasesTheRowOfAPageThatWasInactiveFirst() {
        show(workout(3, 1, 0, current = 1))
        active = false
        compose.waitForIdle()
        active = true
        compose.waitForIdle()
        select(WEIGHT)
        page().performTouchInput { swipeUp() }
        compose.waitForIdle()
        value(WEIGHT).assertIsNotSelected()
        val before = adjusts.size
        crown(2)
        assertEquals("the crown scrolls, it no longer adjusts", before, adjusts.size)
    }

    @Test
    fun anInactiveAllDonePageDoesNotTakeTheCrown() {
        w = workout(3, 3, 3).copy(onAllDone = true)
        compose.setContent { DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { AllDonePage(w, active, actions) } }
        val list = compose.onNodeWithTag(ALL_DONE_TAG)
        fun y() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        active = false
        compose.waitForIdle()
        list.performRotaryScrollInput { rotateToScrollVertically(600f) }
        compose.waitForIdle()
        assertEquals(0f, y(), 0f)
        active = true
        compose.waitForIdle()
        list.performRotaryScrollInput { rotateToScrollVertically(600f) }
        compose.waitForIdle()
        assertTrue("the active page scrolls with the crown", y() > 0f)
    }

    @Test
    fun theHeartRateAndTheAdjustersAreDescribed() {
        show(workout(3, 1, 0, current = 1))
        compose.onNodeWithContentDescription("Heart rate 112").assertExists()
        hr = HrDisplay.Waiting
        compose.onNodeWithContentDescription("Heart rate, no reading").assertExists()
        hr = HrDisplay.Off
        compose.onNodeWithContentDescription("Heart rate off").assertExists()
        for ((f, n) in listOf(WEIGHT to "weight", REPS to "reps", RIR to "RIR")) {
            compose.onNodeWithContentDescription("Decrease $n").assertExists()
            compose.onNodeWithContentDescription("Increase $n").assertExists()
        }
    }

    @Test
    fun minusAndPlusWorkWithoutASelection() {
        show(workout(3, 1, 0, current = 1))
        compose.onNodeWithTag("${adjusterTag(REPS)}-minus").performScrollTo().performClick()
        compose.onNodeWithTag("${adjusterTag(RIR)}-plus").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(REPS to -1, RIR to 1), adjusts)
        listOf(WEIGHT, REPS, RIR).forEach { value(it).assertIsNotSelected() }
    }

    @Test
    fun aLoggedSetReturnsToTheFace() {
        show(workout(3, 1, 0, current = 1))
        assertTrue(faceTopPx() > 0f)
        select(RIR)
        assertTrue(scrollY() > faceTopPx())
        w = workout(3, 2, 0, current = 1)
        compose.waitForIdle()
        assertEquals(faceTopPx(), scrollY(), 0.5f)
        value(RIR).assertIsNotSelected()
    }

    @Test
    fun addSetOnAnOpenExerciseKeepsThePlace() {
        val before = workout(3, 1, 0, current = 1)
        show(before)
        assertTrue(faceTopPx() > 0f)
        text(ADD_SET).performScrollTo()
        val y = scrollY()
        assertTrue(y > faceTopPx())
        w = before.copy(pages = before.pages.toMutableList().also { it[1] = it[1].copy(sets = 4) })
        compose.waitForIdle()
        assertEquals(y, scrollY())
        text("Set 2 / 4").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aLeftPageDropsItsSelection() {
        show(workout(3, 1, 0, current = 1))
        select(WEIGHT)
        active = false
        compose.waitForIdle()
        active = true
        compose.waitForIdle()
        value(WEIGHT).assertIsNotSelected()
    }

    @Test
    fun theFinishedFaceShowsDoneAndTheSetsLogged() {
        show(workout(3, 0, 0, current = 0))
        val onFace = hasAnyAncestor(hasTestTag(DONE_FACE_TAG))
        for (t in listOf("♥ 112", "Bench press", "Done", "3 sets")) compose.onNode(hasText(t) and onFace).assertIsDisplayed()
        compose.onNode(hasTestTag(PROGRESS_DOTS_TAG) and onFace).assertIsDisplayed()
        compose.onAllNodes(hasText("Log") and hasClickAction()).assertCountEquals(0)
        text(FINISH_WORKOUT).performScrollTo()
        text("Target 10 reps · 135 lb · RIR 2").assertExists()
        text(ADD_SET).assertExists()
        compose.onAllNodesWithTag(adjusterTag(WEIGHT)).assertCountEquals(0)
        compose.onAllNodesWithText("3 sets").assertCountEquals(2)
    }

    @Test
    fun theFinishedFaceCountsLoggedSets() {
        show(startWorkout(FIXTURE_DAY, fixtureLogs(5, 0, 0)).copy(current = 0))
        compose.onNode(hasText("5 sets") and hasAnyAncestor(hasTestTag(DONE_FACE_TAG))).assertIsDisplayed()
        val base = workout(0, 0, 0)
        val zero = base.pages[0].let { it.copy(entry = it.entry.copy(sets = 0), sets = 0) }
        w = base.copy(pages = base.pages.toMutableList().also { it[0] = zero })
        compose.onNode(hasText("0 sets") and hasAnyAncestor(hasTestTag(DONE_FACE_TAG))).assertIsDisplayed()
    }

    @Test
    fun finishTakesTwoTapsAndSaysHowManyAreOpen() {
        show(workout(3, 1, 0))
        finishButton().performScrollTo().performClick()
        compose.waitForIdle()
        text("2 not done · tap again").assertIsDisplayed()
        assertEquals(0, finishes)
        w = workout(3, 3, 0)
        text("1 not done · tap again").assertIsDisplayed()
        finishButton().performClick()
        compose.waitForIdle()
        assertEquals(1, finishes)
    }

    @Test
    fun finishWithNothingOpenSaysTapAgain() {
        show(workout(3, 3, 3, current = 1))
        finishButton().performScrollTo().performClick()
        text("Tap again to finish").assertIsDisplayed()
    }

    @Test
    fun finishDisarmsWhenItLeavesTheScreenOrThePage() {
        show(workout(3, 1, 0))
        finishButton().performScrollTo().performClick()
        text("2 not done · tap again").assertExists()
        scrollToTop()
        finishButton().performScrollTo()
        text(FINISH_WORKOUT).assertIsDisplayed()
        finishButton().performClick()
        text("2 not done · tap again").assertExists()
        active = false
        compose.waitForIdle()
        active = true
        compose.waitForIdle()
        text(FINISH_WORKOUT).assertExists()
        assertEquals(0, finishes)
    }

    @Test
    fun theAllDonePage() {
        w = workout(3, 3, 3).copy(onAllDone = true)
        compose.setContent { MaterialTheme { AppScaffold { AllDonePage(w, active, actions) } } }
        val inPage = hasAnyAncestor(hasTestTag(ALL_DONE_TAG))
        compose.onNode(hasText("All sets done") and inPage).assertExists()
        compose.onNode(hasText(FINISH_WORKOUT) and inPage).assertExists()
        compose.onNode(hasText(ADD_SET) and inPage).performClick()
        compose.waitForIdle()
        assertEquals(1, addSets)
        finishButton().performClick()
        text("Tap again to finish").assertExists()
        active = false
        compose.waitForIdle()
        active = true
        compose.waitForIdle()
        text(FINISH_WORKOUT).assertExists()
        finishButton().performClick()
        text("Tap again to finish").assertExists()
        assertEquals(0, finishes)
        finishButton().performClick()
        compose.waitForIdle()
        assertEquals(1, finishes)
    }

    @Test
    fun dotsDescribeTheDay() {
        show(workout(3, 1, 0, current = 1))
        compose.onNodeWithTag(PROGRESS_DOTS_TAG).assertContentDescriptionEquals("Exercise 2 of 3: done, partly done (current), not started")
    }

    @Test
    fun manyExercisesShowThePosition() {
        names = LONG_DAY_NAMES
        show(longDay(12, current = 2))
        compose.onNode(hasText("3 / 12") and hasAnyAncestor(hasTestTag(PROGRESS_DOTS_TAG)), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun theLongestFinishLabelFitsTheSmallestScreen() {
        names = LONG_DAY_NAMES
        showSmallLargest(longDay(12, current = 0))
        scrollToEnd()
        finishButton().assertIsDisplayed().performClick()
        compose.waitForIdle()
        text("12 not done · tap again").assertIsDisplayed()
        assertEquals(emptyList<String>(), clippedLines(compose, under = hasTestTag(FINISH_BUTTON_TAG)))
    }

    @Test
    fun theLogButtonIsATouchTargetOnTheSmallestScreen() {
        // At 192 dp and the default font. At the largest font (x1.24) the face has no room for 48 dp: Log is
        // squeezed to about 37 dp there (spec question for the owner, see the review notes).
        w = workout(3, 1, 0, current = 1)
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { Page() } }
        logButton().assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theLogButtonKeepsItsLabelAtTheLargestFont() {
        w = workout(3, 1, 0, current = 1)
        compose.setContent { DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { Page() } }
        compose.assertLabelInsideButton("Log", FACE_BUTTON_FLOOR_SMALL_LARGEST)
    }

    @Test
    fun theSetFaceFitsTheSmallestScreenAtTheLargestFont() {
        names = longNames
        showSmallLargest(heavyWorkout())
        text("reps · 1002.5 lb").assertExists()
        val frame = compose.onNodeWithTag(DEVICE_FRAME_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        for (n in listOf(logButton(), compose.onNodeWithTag(PROGRESS_DOTS_TAG))) {
            val b = n.getUnclippedBoundsInRoot()
            assertTrue("$b inside $frame", b.left >= frame.left && b.top >= frame.top && b.right <= frame.right && b.bottom <= frame.bottom)
        }
        assertEquals(emptyList<String>(), clippedLines(compose))
    }

    /** The rest ends by itself under a tap aimed at Skip: that tap must not log (Log sits where Skip was). */
    @Test
    fun logIgnoresTapsJustAfterARestEnds() {
        show(workout(1, 0, 0).resting(RestTimer(120_000, 120, false)))
        compose.onNodeWithTag(REST_FACE_TAG).assertIsDisplayed()
        w = w.restEnded()
        compose.waitForIdle()
        compose.onNodeWithTag(SET_FACE_TAG).assertIsDisplayed()
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(0, logs)
        clock += LOG_GUARD_MS
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(1, logs)
    }

    /** A page the workout moves to (it becomes the active one) ignores a tap meant for the face it replaced. */
    @Test
    fun logIgnoresTapsJustAfterThePageBecomesActive() {
        active = false
        show(workout(0, 0, 0))
        active = true
        compose.waitForIdle()
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(0, logs)
        clock += LOG_GUARD_MS
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(1, logs)
    }

    /** A page composed while not yet settled (sliding in after the workout moved) ignores Log from its first frame. */
    @Test
    fun logIgnoresTapsOnAPageComposedBeforeItSettles() {
        active = false
        show(workout(0, 0, 0))
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(0, logs)
        clock += LOG_GUARD_MS // a page that is not the settled one never logs, guard or not
        logButton().performClick()
        compose.waitForIdle()
        assertEquals(0, logs)
    }

    @Test
    fun theAllDonePageOffersAddSetOnlyWhenThereAreExercises() {
        w = workout(3, 3, 3).copy(onAllDone = true)
        compose.setContent { MaterialTheme { AppScaffold { AllDonePage(w, active, actions) } } }
        text(ADD_SET).assertExists()
        w = startWorkout(FIXTURE_DAY.copy(entries = emptyList()), emptyList()).copy(onAllDone = true)
        compose.waitForIdle()
        text("All sets done").assertExists()
        compose.onAllNodesWithText(ADD_SET).assertCountEquals(0)
    }

    // Task 4: the sets done so far, above the face.

    @Test
    fun aPageWithDoneSetsOpensOnItsFace() {
        show(workout(3, 2, 0, current = 1))
        listOf(text("♥ 112"), text("Seated cable row"), text("Set 3 / 3"), text("12"), text("reps · 90 lb"), logButton(), compose.onNodeWithTag(PROGRESS_DOTS_TAG))
            .forEach { it.assertIsDisplayed() }
        compose.onNodeWithTag(DONE_HINT_TAG).assertIsDisplayed().assertContentDescriptionEquals("2 sets done above")
        compose.onNodeWithTag(doneSetTag(1)).assertIsNotDisplayed()
        assertTrue(faceTopPx() > 0f)
        assertEquals(faceTopPx(), scrollY(), 0.5f)
    }

    @Test
    fun theFirstFrameIsAlreadyOnTheFace() {
        compose.mainClock.autoAdvance = false
        w = workout(3, 2, 0, current = 1)
        compose.setContent { MaterialTheme { AppScaffold { Page() } } }
        compose.mainClock.advanceTimeByFrame()
        assertTrue(faceTopPx() > 0f)
        assertEquals("no frame shows the list on open", faceTopPx(), scrollY(), 0.5f)
    }

    @Test
    fun aPageWithoutDoneSetsHasNoHintAndOpensAtZero() {
        show(workout(3, 0, 0, current = 1))
        compose.onAllNodesWithTag(DONE_HINT_TAG).assertCountEquals(0)
        compose.onAllNodesWithTag(DONE_SETS_TAG).assertCountEquals(0)
        assertEquals(0f, scrollY())
    }

    @Test
    fun theCrownTurnedBackShowsTheDoneSets() {
        show(workout(3, 2, 0, current = 1))
        crown(-6)
        compose.waitForIdle()
        val first = text("✓ Set 1 · 12 × 90 lb").assertIsDisplayed()
        val second = text("✓ Set 2 · 12 × 90 lb").assertIsDisplayed()
        assertInOrder(first, second)
        assertEquals(emptyList<Pair<Field, Int>>(), adjusts)
    }

    @Test
    fun aSwipeDownShowsTheDoneSets() {
        show(workout(3, 2, 0, current = 1))
        page().performTouchInput { swipeDown() }
        compose.waitForIdle()
        compose.onNodeWithTag(doneSetTag(1)).assertIsDisplayed()
    }

    @Test
    fun tappingADoneSetOpensItsEdit() {
        show(workout(3, 2, 0, current = 1))
        compose.onNodeWithTag(doneSetTag(2)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(1 to "log-5"), edits)
    }

    /** A done row changes height while the logged count (and so the next set) stays: the face stays where it is. */
    @Test
    fun aDoneRowThatChangesHeightKeepsTheFaceInPlace() {
        show(workout(3, 2, 0, current = 1))
        val before = faceTopPx()
        assertTrue(before > 0f)
        assertEquals(before, scrollY(), 0.5f)
        // Set 2 becomes a phone row read-only on this page (no reps unit): plain text, not a button, so the block's
        // height changes; page 1 still has 2 sets logged.
        val big = LogRow("phone-big", 2, 1002, 100.0, 10000.0, null, Instant.EPOCH.plusSeconds(99), 2)
        w = startWorkout(FIXTURE_DAY, fixtureLogs(3, 1, 0) + big).copy(current = 1)
        compose.waitForIdle()
        text("Set 3 / 3").assertIsDisplayed()
        assertTrue("the block's height changed", abs(faceTopPx() - before) > 1f)
        assertEquals("the face stays in place", faceTopPx(), scrollY(), 0.5f)
    }

    @Test
    fun aRowInAnotherRepsUnitIsListedReadOnly() {
        page = 1
        val minutes = LogRow("phone-min", 2, 1002, 12.0, 90.0, 2.0, Instant.EPOCH.plusSeconds(99), weightUnit = 2, repsUnit = 4)
        show(startWorkout(FIXTURE_DAY, fixtureLogs(3, 1, 0) + minutes))
        compose.onNodeWithTag(doneSetTag(2)).assertExists().assert(!hasClickAction())
        assertReadOnly("✓ Set 2 · 12 × 90 lb")
        w = startWorkout(FIXTURE_DAY, fixtureLogs(3, 1, 0) + minutes.copy(weight = null, weightUnit = null))
        compose.waitForIdle()
        assertReadOnly("✓ Set 2 · 12 min")
    }

    @Test
    fun aRowInAnotherUnitIsListedButNotTappable() {
        page = 1
        show(startWorkout(FIXTURE_DAY, fixtureLogs(3, 1, 0) + phoneKgRow()))
        assertReadOnly("✓ Set 2 · 12 × 40 kg")
        compose.onNodeWithTag(doneSetTag(1)).assert(hasClickAction())
    }

    @Test
    fun anLbRowOnAKgPageIsListedReadOnly() {
        page = 0
        val kgDay = FIXTURE_DAY.copy(entries = FIXTURE_DAY.entries.map { it.copy(target = it.target.copy(weightUnit = 1)) })
        show(startWorkout(kgDay, listOf(LogRow("phone-lb", 1, 1001, 10.0, 135.0, 2.0, Instant.EPOCH.plusSeconds(99), weightUnit = 2, repsUnit = 1))))
        assertReadOnly("✓ Set 1 · 10 × 135 lb")
    }

    @Test
    fun doneSetsShowDuringARest() {
        show(workout(2, 0, 0).resting(RestTimer(120_000, 120, false)))
        compose.onNodeWithTag(REST_FACE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(DONE_HINT_TAG).assertIsDisplayed().assertContentDescriptionEquals("2 sets done above")
        crown(-6)
        compose.waitForIdle()
        assertInOrder(text("✓ Set 1 · 10 × 135 lb").assertIsDisplayed(), text("✓ Set 2 · 10 × 135 lb").assertIsDisplayed())
    }

    @Test
    fun doneSetRowsAreTouchTargets() {
        var scale by mutableStateOf(1f)
        w = workout(3, 2, 0, current = 1)
        compose.setContent { DeviceFrame(SMALL_ROUND, scale) { Page() } }
        for (s in listOf(1f, LARGEST_FONT_SCALE)) {
            scale = s
            compose.waitForIdle()
            for (n in 1..2) {
                val b = compose.onNodeWithTag(doneSetTag(n)).performScrollTo().assert(hasClickAction()).fetchSemanticsNode().touchBoundsInRoot
                assertTrue("row $n at x$s: $b", b.height >= 44f && b.width >= 44f)
            }
        }
    }

    @Test
    fun theHintKeepsTheFaceButtons() {
        var scale by mutableStateOf(1f)
        w = workout(3, 2, 0, current = 1)
        compose.setContent { DeviceFrame(SMALL_ROUND, scale) { Page() } }
        compose.onNodeWithTag(DONE_HINT_TAG).assertIsDisplayed()
        logButton().assertHeightIsAtLeast(48.dp)
        scale = LARGEST_FONT_SCALE
        compose.waitForIdle()
        compose.onNodeWithTag(DONE_HINT_TAG).assertIsDisplayed()
        compose.assertLabelInsideButton("Log", FACE_BUTTON_FLOOR_SMALL_LARGEST)
    }

    // 0.2.2 Task 5: Skip has its own guard, armed only by guardFromStart (the first composition after an edit).

    @Test
    fun skipWorksStraightAfterLogAndAfterASwipe() {
        var skips = 0
        var shown by mutableStateOf(workout(1, 0, 0))
        val pager = WorkoutActions(
            onSelectPage = { shown = shown.select(it) },
            onLog = { shown = shown.withLogs(FIXTURE_DAY, fixtureLogs(2, 0, 0)).resting(RestTimer(120_000, 120, false)) },
            onSkip = { skips++ },
        )
        compose.setContent { MaterialTheme { AppScaffold { WorkoutScreen(shown, NAMES, HrDisplay.Fresh(112), pager, now = { 0L }) } } }
        compose.waitForIdle()
        fun onPage(i: Int) = hasAnyAncestor(hasTestTag(workoutPageTag(i)))
        compose.onNode(hasText("Log") and hasClickAction() and onPage(0)).performClick()
        compose.waitForIdle()
        compose.onNode(hasTestTag(REST_FACE_TAG) and onPage(0)).assertIsDisplayed()
        compose.onNode(hasText(SKIP) and hasClickAction() and onPage(0)).performClick()
        compose.waitForIdle()
        assertEquals("Skip straight after Log", 1, skips)
        compose.onNodeWithTag(WORKOUT_PAGER_TAG).performTouchInput { swipe(Offset(width * 0.75f, centerY), Offset(width * 0.25f, centerY)) }
        compose.waitForIdle()
        compose.onNode(hasTestTag(REST_FACE_TAG) and onPage(1)).assertIsDisplayed()
        compose.onNode(hasText(SKIP) and hasClickAction() and onPage(1)).performClick()
        compose.waitForIdle()
        assertEquals("Skip straight after a swipe", 2, skips)
    }
}
