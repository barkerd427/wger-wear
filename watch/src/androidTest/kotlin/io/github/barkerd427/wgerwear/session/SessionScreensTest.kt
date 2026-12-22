package io.github.barkerd427.wgerwear.session

import android.content.Context
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.HrReading
import io.github.barkerd427.wgerwear.core.session.SessionState
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The fix-round screens: the takeover question, the timed screen's "Heart rate off" and two-tap finish, the idle prompt. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SessionScreensTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun takeOverAsksWithTwoChoices() {
        val picked = mutableListOf<HrChoice>()
        compose.setContent { TakeOverScreen(onChoice = { picked += it }) }
        compose.onNodeWithText(TAKE_OVER_QUESTION).assertExists()
        compose.onNodeWithText(WITHOUT_HR).performClick()
        compose.onNodeWithText(TAKE_OVER).performClick()
        assertEquals(listOf(HrChoice.WITHOUT_HR, HrChoice.TAKE_OVER), picked)
    }

    @Test
    fun timedScreenSaysHeartRateOffAndFinishesInTwoTaps() {
        var finished = 0
        compose.setContent {
            TimedScreen(SessionState.Timed(ExerciseKind.WALK, 30, "Heart rate 120–135 bpm", 0), hr = HrDisplay.Off, onFinish = { finished++ })
        }
        compose.onNodeWithText(HR_OFF).assertExists()
        compose.onNodeWithText(FINISH).performClick()
        assertEquals("one tap never finishes", 0, finished)
        compose.onNodeWithText(FINISH_CONFIRM).performClick()
        assertEquals(1, finished)
    }

    /** W1: the idle prompt offers Continue and Finish, nothing that stops or warns. */
    @Test
    fun idlePromptOffersContinueAndFinishOnly() {
        compose.setContent { IdlePromptScreen(onContinue = {}, onFinish = {}) }
        compose.onNodeWithText("Continue").assertExists()
        compose.onNodeWithText(FINISH).assertExists() // on the first screen, scrolling in under the bottom edge
        // Swipe to the end of the list first: an "absent" check inside a lazy list is vacuous for items
        // that were never composed.
        compose.onNode(hasScrollToNodeAction()).performTouchInput { swipeUp() }
        compose.onAllNodesWithText("Symptoms", substring = true).assertCountEquals(0)
    }

    /** The sensor says the watch is off the wrist: the set face shows it, whatever the last number was. */
    @Test
    fun offWristShowsNotOnWrist() {
        val source = FakeHrSource()
        val reading = MutableStateFlow<HrReading?>(HrReading(112, Instant.now()))
        compose.setContent {
            val hr = rememberHrDisplay(MutableStateFlow(true), reading, source.availability)
            MaterialTheme { AppScaffold { ExercisePageScreen(workout(3, 1, 0, current = 1), 1, NAMES, hr, true, WorkoutActions()) } }
        }
        compose.onNodeWithText("♥ 112").assertExists()
        source.availability.value = HrAvailability.OFF_BODY
        compose.onNodeWithText("♥ not on wrist").assertExists()
    }

    // ---- 0.2.2 Task 5: a logged set fixed from the page, through SessionRoute ---------------------

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dbName = "session-screens-test.db"
    private var g: Graph? = null

    /** The elapsed clock the pages measure their Log and Skip guards on. */
    @Volatile private var clock = 0L

    @After
    fun tearDown() {
        val graph = g
        runBlocking {
            if (graph != null) {
                graph.sessions.active.value?.vm?.let { if (it.state.value !is SessionState.Finished) it.finish() }
                graph.sessions.cancelHoldForTest()
                SessionService.stopForTest(context)
                clearAccountData(graph.db)
                graph.db.close()
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    /** Today's three exercises (lb) open in a session on its own graph, shown through [SessionRoute] on [clock]. */
    private fun route(): ActiveSession {
        context.deleteDatabase(dbName)
        val graph = Graph(context, scope, storeName = "session-screens-test-tokens", dbFilename = dbName, sessionConnect = false, sessionPermitted = { false })
        g = graph
        val a = runBlocking {
            seedThreeExercisesToday(graph)
            val opened = (graph.sessions.open() as OpenResult.Opened).session
            until("set screen") { opened.vm.state.value is SessionState.Set }
            opened
        }
        compose.setContent { MaterialTheme { AppScaffold { SessionRoute(a.vm, a.names, scope, onClose = {}, now = { clock }) } } }
        compose.waitForIdle()
        return a
    }

    private fun onPage0() = hasAnyAncestor(hasTestTag(workoutPageTag(0)))

    private fun logButton() = compose.onNode(hasText("Log") and hasClickAction() and onPage0())

    private fun skipButton() = compose.onNode(hasText(SKIP) and hasClickAction() and onPage0())

    private fun stateOf(a: ActiveSession) = a.vm.state.value

    private fun count(): Long = runBlocking { requireNotNull(g).db.get("SELECT count(*) FROM manager_workoutlog") { it.getLong(0) ?: 0L } }

    private fun weights(): List<Double> =
        runBlocking { requireNotNull(g).db.getAll("SELECT weight FROM manager_workoutlog") { requireNotNull(it.getDouble(0)) } }

    private fun waitFor(what: String, cond: () -> Boolean) {
        try {
            compose.waitUntil(10_000) { cond() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    /** The crown turned back on page 0 until set 1 shows, then a tap on it: the edit opens. */
    private fun openSetOne(a: ActiveSession) {
        val page = compose.onNode(hasTestTag(PAGE_SCROLL_TAG) and onPage0())
        page.performRotaryScrollInput { rotateToScrollVertically(-6 * CROWN_DETENT_PX) }
        compose.waitForIdle()
        compose.onNodeWithTag(doneSetTag(1)).assertIsDisplayed().performClick()
        waitFor("the edit") { stateOf(a) is SessionState.EditSet }
        compose.waitForIdle()
    }

    /** "+" on the edit's weight, then Save; back on the pages. */
    private fun stepWeightAndSave(a: ActiveSession) {
        compose.onNodeWithTag("${editAdjusterTag(Field.WEIGHT)}-plus").performClick()
        waitFor("the draft stepped") { (stateOf(a) as? SessionState.EditSet)?.edit?.weight == 140.0 }
        compose.onNodeWithTag(EDIT_SET_TAG).performScrollToNode(hasText(SAVE))
        compose.onNode(hasText(SAVE) and hasClickAction()).performClick()
        waitFor("the edit closed") { stateOf(a) !is SessionState.EditSet }
        compose.waitForIdle()
    }

    @Test
    fun aLoggedSetIsFixedFromThePage() {
        val a = route()
        logButton().performClick()
        waitFor("rest") { stateOf(a) is SessionState.Rest }
        compose.waitForIdle()
        skipButton().performClick()
        waitFor("set 2") { stateOf(a) is SessionState.Set }
        compose.waitForIdle()
        val plus = compose.onNode(hasTestTag("${adjusterTag(Field.WEIGHT)}-plus") and onPage0())
        plus.performScrollTo().performClick()
        plus.performClick()
        compose.waitForIdle()
        compose.onNode(hasTestTag("${adjusterTag(Field.WEIGHT)}-value") and onPage0(), useUnmergedTree = true).assertTextEquals("145 lb")
        openSetOne(a)
        compose.onNodeWithTag("${editAdjusterTag(Field.WEIGHT)}-value", useUnmergedTree = true).assertTextEquals("135 lb")
        stepWeightAndSave(a)
        compose.onNode(hasText("Set 2 / 3") and onPage0()).assertIsDisplayed()
        assertEquals(listOf(140.0), weights())
        assertEquals(1L, count())
        compose.onNode(hasText("✓ Set 1 · 10 × 140 lb") and onPage0()).assertExists()
    }

    @Test
    fun aTapJustAfterLeavingTheEditDoesNotLog() {
        val a = route()
        logButton().performClick()
        waitFor("rest") { stateOf(a) is SessionState.Rest }
        compose.waitForIdle()
        skipButton().performClick()
        waitFor("set 2") { stateOf(a) is SessionState.Set }
        compose.waitForIdle()
        clock += 10_000 // past every guard the log and the skip started
        openSetOne(a)
        stepWeightAndSave(a)
        clock += LOG_GUARD_MS - 1
        logButton().performClick()
        compose.waitForIdle()
        Thread.sleep(500)
        assertEquals("a tap just after the edit does not log", 1L, count())
        clock += LOG_GUARD_MS
        logButton().performClick()
        waitFor("the second set logged") { count() == 2L }
    }

    @Test
    fun aTapJustAfterLeavingTheEditDoesNotSkip() {
        val a = route()
        logButton().performClick()
        waitFor("rest") { stateOf(a) is SessionState.Rest }
        compose.waitForIdle()
        clock += 10_000
        openSetOne(a)
        stepWeightAndSave(a)
        assertTrue(stateOf(a) is SessionState.Rest)
        clock += LOG_GUARD_MS - 1
        skipButton().performClick()
        compose.waitForIdle()
        Thread.sleep(500)
        assertTrue("a tap just after the edit does not skip", stateOf(a) is SessionState.Rest)
        clock += LOG_GUARD_MS
        skipButton().performClick()
        waitFor("skipped") { stateOf(a) is SessionState.Set }
    }
}
