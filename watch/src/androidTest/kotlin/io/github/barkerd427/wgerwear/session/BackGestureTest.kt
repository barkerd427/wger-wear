package io.github.barkerd427.wgerwear.session

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.MainActivity
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.SessionViewModel
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.tile.EXTRA_START_TODAY
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Spec §5.2, back from the exercise pages, in the real app with real system input (`input swipe`): Compose's
 * `performTouchInput` bypasses the window, so it can show neither the system's swipe-to-dismiss nor a conflict
 * with it. Back closes the activity and keeps the session; reopening shows the current exercise (or All done).
 */
@RunWith(AndroidJUnit4::class)
class BackGestureTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val g get() = (context as App).graph

    @Before
    fun setUp() = runBlocking {
        grantSessionPermissions(context)
        g.tokenManager.load()
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "back-gesture")) {}
        clearAccountData(g.db)
        seedThreeExercisesToday(g)
    }

    @After
    fun tearDown() = runBlocking {
        finishSession()
        g.sessions.close()
        runCatching { g.tokenManager.signOut() }
        clearAccountData(g.db)
    }

    private fun startIntent() = Intent(context, MainActivity::class.java)
        .putExtra(EXTRA_START_TODAY, true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun reopenIntent() = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private val vm: SessionViewModel get() = g.sessions.active.value!!.vm

    private fun entryOf(s: SessionState?): Long? = (s as? SessionState.Set)?.step?.entry?.slotEntryId

    private suspend fun onSetOf(entry: Long) = until("the set face of entry $entry") { entryOf(g.sessions.active.value?.vm?.state?.value) == entry }

    private suspend fun logs() = g.db.get("SELECT count(*) FROM manager_workoutlog") { it.getLong(0)!! }

    // Real swipes through the window, at the screen's vertical middle.
    private val width get() = context.resources.displayMetrics.widthPixels
    private val middleY get() = context.resources.displayMetrics.heightPixels / 2

    private fun swipe(fromX: Int, toX: Int) {
        shell("input swipe $fromX $middleY $toX $middleY 200")
        Thread.sleep(1_500) // the settle, or the window's dismiss animation
    }

    private fun middleSwipeRight() = swipe(width / 2, width - 1)

    private fun edgeSwipeRight() = swipe(2, width - 1)

    private fun swipeLeft() = swipe(width * 8 / 10, width * 2 / 10)

    private val height get() = context.resources.displayMetrics.heightPixels

    /** A real swipe from ([x1], [y1]) to ([x2], [y2]). */
    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int) {
        shell("input swipe $x1 $y1 $x2 $y2 200")
        Thread.sleep(1_500)
    }

    /** [a]'s lifecycle state, read on the main thread. */
    private fun stateOf(a: Activity): Lifecycle.State {
        var st = Lifecycle.State.INITIALIZED
        InstrumentationRegistry.getInstrumentation().runOnMainSync { st = (a as MainActivity).lifecycle.currentState }
        return st
    }

    /** Leave the app for the watch face (the side button), the activity kept. */
    private fun home(a: Activity) {
        shell("input keyevent KEYCODE_HOME")
        runBlocking { until("the activity stops") { stateOf(a) == Lifecycle.State.CREATED } }
    }

    /**
     * Back from the watch face as the session's ongoing chip does (an explicit intent in a new task): the same activity
     * comes to the front, no new one. These checks read [a] itself, not through the [ActivityScenario].
     */
    private fun returnToTheApp(a: Activity) {
        shell("am start -n ${context.packageName}/${MainActivity::class.java.name}")
        runBlocking { until("the same activity resumes") { stateOf(a) == Lifecycle.State.RESUMED } }
        Thread.sleep(1_000)
    }

    private fun assertStillOpen(scenario: ActivityScenario<MainActivity>, a: Activity) {
        assertFalse("still open", a.isFinishing || a.isDestroyed)
        assertEquals(Lifecycle.State.RESUMED, scenario.state)
    }

    private fun launchOnTheSetFace(): Pair<ActivityScenario<MainActivity>, Activity> {
        val scenario = ActivityScenario.launch<MainActivity>(startIntent())
        var activity: Activity? = null
        scenario.onActivity { activity = it }
        runBlocking {
            onSetOf(300)
            shownTag(scenario, SET_FACE_TAG)
        }
        Thread.sleep(3_000) // input sent while the window still opens (its transition) is dropped
        return scenario to activity!!
    }

    private fun relaunch(): ActivityScenario<MainActivity> = ActivityScenario.launch(reopenIntent())

    private suspend fun closed(a: Activity) = until("the activity closes") { a.isFinishing || a.isDestroyed }

    /**
     * Whether a node matching [match] is on screen: read from the app's own semantics tree, because a Compose test
     * rule would drive the app's frame clock itself (the rest face's countdown then never lets it go idle). A node of a
     * page the pager does not rest on lies (partly) beside the screen and does not count.
     */
    private fun visible(scenario: ActivityScenario<MainActivity>, match: (SemanticsNode) -> Boolean): Boolean {
        var found = false
        scenario.onActivity { a -> found = visibleIn(a, match) }
        return found
    }

    private fun visibleIn(a: Activity, match: (SemanticsNode) -> Boolean): Boolean {
        val decor = a.window.decorView
        val root = composeRoot(decor) ?: return false
        return root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).any { n ->
            val b = n.boundsInWindow
            match(n) && b.width > 0f && b.height > 0f &&
                b.left >= -1f && b.right <= decor.width + 1f && b.top < decor.height && b.bottom > 0f
        }
    }

    /** As [shown], read from [a] itself (on the main thread). */
    private suspend fun shownIn(a: Activity, text: String) = until("\"$text\" shown") {
        var found = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = visibleIn(a) { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(text) } == true }
        }
        found
    }

    private fun composeRoot(v: View): ViewRootForTest? {
        if (v is ViewRootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) composeRoot(v.getChildAt(i))?.let { return it }
        return null
    }

    private suspend fun shown(scenario: ActivityScenario<MainActivity>, text: String) = until("\"$text\" shown") {
        visible(scenario) { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(text) } == true }
    }

    private suspend fun shownTag(scenario: ActivityScenario<MainActivity>, tag: String) = until("$tag shown") {
        visible(scenario) { n -> n.config.getOrNull(SemanticsProperties.TestTag) == tag }
    }

    private suspend fun finishSession() {
        val v = g.sessions.active.value?.vm ?: return
        v.finish()
        until("finished") { v.state.value is SessionState.Finished }
    }

    @Test
    fun swipingRightOnTheFirstPageClosesTheAppAndKeepsTheSession() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            middleSwipeRight()
            closed(activity)
            assertTrue("the session is live", g.sessions.live())
            assertEquals(300L, entryOf(vm.state.value))
            assertEquals("nothing written by the swipe", 0L, logs())
        }
        finishSession()
    }

    @Test
    fun anEdgeSwipeOnALaterPageClosesTheApp() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            swipeLeft()
            onSetOf(301)
            edgeSwipeRight()
            closed(activity)
            assertTrue(g.sessions.live())
            assertEquals(301L, entryOf(vm.state.value))
        }
        finishSession()
    }

    @Test
    fun aMiddleSwipeOnALaterPageGoesBackOnePage() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            swipeLeft()
            onSetOf(301)
            middleSwipeRight()
            onSetOf(300)
            Thread.sleep(1_000)
            assertFalse("still open", activity.isFinishing || activity.isDestroyed)
            assertEquals(Lifecycle.State.RESUMED, it.state)
        }
        finishSession()
    }

    @Test
    fun reopeningShowsTheCurrentExercise() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            swipeLeft()
            onSetOf(301)
            edgeSwipeRight()
            closed(activity)
        }
        relaunch().use {
            shown(it, "Seated cable row")
            shown(it, "Set 1 / 3")
        }
        finishSession()
    }

    @Test
    fun reopeningDuringARestShowsTheRestFace() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            vm.logSet(0) // the set face of page 0 is shown
            until("rest") { vm.state.value is SessionState.Rest }
            shownTag(it, REST_FACE_TAG)
            middleSwipeRight()
            closed(activity)
        }
        relaunch().use {
            shownTag(it, REST_FACE_TAG)
            shown(it, "Next: set 2 / 3")
        }
        finishSession()
    }

    @Test
    fun reopeningAfterTheRestEndedShowsTheNextSet() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            vm.logSet(0) // the set face of page 0 is shown
            until("rest") { vm.state.value is SessionState.Rest }
            shownTag(it, REST_FACE_TAG)
            middleSwipeRight()
            closed(activity)
        }
        vm.skipRest()
        relaunch().use {
            shown(it, "Set 2 / 3")
        }
        finishSession()
    }

    @Test
    fun reopeningACompleteDayShowsAllDone() = runBlocking<Unit> {
        // One entry of one set (both seeds use routine 7: the set-up's goes first).
        clearAccountData(g.db)
        seedStrengthToday(g, sets = 1)
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            vm.logSet(0) // the set face of page 0 is shown
            until("rest") { vm.state.value is SessionState.Rest }
            vm.skipRest()
            until("all done") { vm.state.value is SessionState.AllDone }
            shown(it, "All sets done")
            Thread.sleep(1_500) // the pager's own move to the All-done page ends before the wearer swipes
            middleSwipeRight()
            until("the finished page") { vm.state.value is SessionState.ExerciseDone }
            middleSwipeRight()
            closed(activity)
        }
        relaunch().use {
            shown(it, "All sets done")
        }
        finishSession()
    }

    @Test
    fun aVerticalSwipeOnTheFirstPageKeepsTheAppOpen() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            swipe(width / 2, height * 3 / 4, width / 2, height / 4)
            assertStillOpen(it, activity)
            swipe(width / 2, height / 4, width / 2, height * 3 / 4)
            assertStillOpen(it, activity)
            assertEquals(300L, entryOf(vm.state.value))
        }
        finishSession()
    }

    @Test
    fun aMostlyVerticalDiagonalOnTheFirstPageKeepsTheAppOpen() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            // Right by a quarter of the width while down by half the height.
            swipe(width * 3 / 10, height / 4, width * 11 / 20, height * 3 / 4)
            assertStillOpen(it, activity)
            assertEquals(300L, entryOf(vm.state.value))
        }
        finishSession()
    }

    @Test
    fun aSwipeLeftOnTheFirstPageGoesToPageTwo() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            swipeLeft()
            onSetOf(301)
            shown(it, "Seated cable row")
            assertStillOpen(it, activity)
        }
        finishSession()
    }

    /** §5.2: coming back to the activity left with the side button is reopening too: All done shows when it exists. */
    @Test
    fun returningWithoutARelaunchShowsAllDone() = runBlocking<Unit> {
        clearAccountData(g.db)
        seedStrengthToday(g, sets = 1)
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            vm.logSet(0)
            until("rest") { vm.state.value is SessionState.Rest }
            vm.skipRest()
            until("all done") { vm.state.value is SessionState.AllDone }
            shown(it, "All sets done")
            Thread.sleep(1_500) // the pager's own move to the All-done page ends before the wearer swipes
            middleSwipeRight()
            until("the finished page") { vm.state.value is SessionState.ExerciseDone }
            home(activity)
            returnToTheApp(activity)
            assertFalse("the same activity", activity.isDestroyed)
            until("all done again") { vm.state.value is SessionState.AllDone }
            shownIn(activity, "All sets done")
        }
        finishSession()
    }

    /** Control: returning to a set face leaves it as it was. */
    @Test
    fun returningWithoutARelaunchKeepsTheSetFace() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            swipeLeft()
            onSetOf(301)
            home(activity)
            returnToTheApp(activity)
            assertFalse("the same activity", activity.isDestroyed)
            shownIn(activity, "Seated cable row")
            shownIn(activity, "Set 1 / 3")
            assertEquals(301L, entryOf(vm.state.value))
        }
        finishSession()
    }

    // ---- Task 5: the edit screen of a logged set ------------------------------------------------

    /** The window bounds of the first on-screen node tagged [tag], read from [a] itself. */
    private fun boundsOf(a: Activity, tag: String): Rect? {
        var r: Rect? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val decor = a.window.decorView
            val root = composeRoot(decor) ?: return@runOnMainSync
            r = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).firstOrNull { n ->
                val b = n.boundsInWindow
                n.config.getOrNull(SemanticsProperties.TestTag) == tag && b.width > 0f && b.height > 0f &&
                    b.top >= 0f && b.bottom <= decor.height && b.left >= -1f && b.right <= decor.width + 1f
            }?.boundsInWindow
        }
        return r
    }

    /** A real tap on the centre of the node tagged [tag], once it is wholly on screen. */
    private suspend fun tapTag(a: Activity, tag: String) {
        until("$tag on screen") { boundsOf(a, tag) != null }
        val b = requireNotNull(boundsOf(a, tag))
        shell("input tap ${b.center.x.toInt()} ${b.center.y.toInt()}")
        Thread.sleep(500)
    }

    /** The crown turned back (toward the page's top) until the node tagged [tag] is wholly on screen. */
    private suspend fun crownBackTo(a: Activity, tag: String) {
        until("$tag shown by the crown", timeoutMs = 15_000) {
            if (boundsOf(a, tag) != null) {
                true
            } else {
                shell("input rotaryencoder scroll --axis SCROLL,2")
                Thread.sleep(300)
                false
            }
        }
    }

    private suspend fun loggedWeights(): List<Double> =
        g.db.getAll("SELECT weight FROM manager_workoutlog") { requireNotNull(it.getDouble(0)) }

    /**
     * Logs set 1 of page 0, skips the rest, then opens set 1 from the page with real input (the crown, a tap) and
     * steps its weight up once (135 to 140 lb), on the edit screen.
     */
    private suspend fun openTheEditAndStepTheWeight(scenario: ActivityScenario<MainActivity>, a: Activity) {
        vm.logSet(0)
        until("rest") { vm.state.value is SessionState.Rest }
        vm.skipRest()
        onSetOf(300)
        shownTag(scenario, SET_FACE_TAG)
        Thread.sleep(1_000)
        crownBackTo(a, doneSetTag(1))
        tapTag(a, doneSetTag(1))
        until("the edit") { vm.state.value is SessionState.EditSet }
        shownTag(scenario, EDIT_SET_TAG)
        tapTag(a, "${editAdjusterTag(Field.WEIGHT)}-plus")
        until("the draft stepped") { (vm.state.value as? SessionState.EditSet)?.edit?.weight == 140.0 }
    }

    private suspend fun assertLeftTheEditWithoutSaving(scenario: ActivityScenario<MainActivity>, a: Activity) {
        until("the set face again") { vm.state.value is SessionState.Set }
        Thread.sleep(1_000)
        assertFalse("still open", a.isFinishing || a.isDestroyed)
        assertEquals(Lifecycle.State.RESUMED, stateOf(a))
        assertEquals(Lifecycle.State.RESUMED, scenario.state)
        assertEquals("one row, its weight unchanged", listOf(135.0), loggedWeights())
        assertEquals(1L, logs())
    }

    @Test
    fun aSwipeRightOnTheEditScreenLeavesItWithoutSaving() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            openTheEditAndStepTheWeight(it, activity)
            middleSwipeRight()
            assertLeftTheEditWithoutSaving(it, activity)
        }
        finishSession()
    }

    @Test
    fun anEdgeSwipeOnTheEditScreenAlsoLeavesIt() = runBlocking<Unit> {
        val (scenario, activity) = launchOnTheSetFace()
        scenario.use {
            openTheEditAndStepTheWeight(it, activity)
            edgeSwipeRight()
            assertLeftTheEditWithoutSaving(it, activity)
        }
        finishSession()
    }
}
