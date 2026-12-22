package io.github.barkerd427.wgerwear.session

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.MainActivity
import io.github.barkerd427.wgerwear.Presence
import io.github.barkerd427.wgerwear.PresenceTracker
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 7: notification 43, "Open wger to finish uploading", on a graph of the test's own (MockEngine server,
 * a one second hold, a CRUD queue nobody drains until the test clears it), with the test's own presence
 * tracker and notice. MainActivity runs only for its real lifecycle: what it shows is never asserted.
 */
@RunWith(AndroidJUnit4::class)
class UploadNoticeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dbName = "upload-notice-test.db"
    private lateinit var g: Graph
    private lateinit var tracker: PresenceTracker
    private var unregister: AutoCloseable? = null
    private var scenario: ActivityScenario<MainActivity>? = null
    private var watcher: Job? = null

    @Volatile private var source = FakeHrSource()

    private val nm get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() = runBlocking<Unit> {
        grantSessionPermissions(context)
        val app = context.applicationContext as App
        // The app's own watcher cancels a stale notice once, then never acts again: let it finish first.
        withTimeout(10_000) { app.uploadNotice.firstStep.await() }
        nm.cancel(UploadNotice.ID)
        context.deleteDatabase(dbName)
        g = Graph(
            context, scope, storeName = "upload-notice-test-tokens", dbFilename = dbName, sessionConnect = false,
            hrSourceFactory = { source }, httpEngine = FakeWger().engine,
        )
        g.uploadHold = Duration.ofSeconds(1)
        g.kicker = RecordingKicker(context) { g.sessions.holdsConnection }
        g.tokenManager.load()
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "notice")) {}
        seedStrengthToday(g)
        tracker = PresenceTracker(context, scope)
        unregister = tracker.register(app)
        val notice = UploadNotice(context, noticeInputs(g, tracker.state))
        g.noticeHooks = notice
        watcher = scope.launch { notice.watch() }
        withTimeout(10_000) { notice.firstStep.await() }
    }

    @After
    fun tearDown() {
        runBlocking {
            if (::g.isInitialized) {
                g.sessions.cancelHoldForTest()
                g.recorder.cancelHoldForTest()
            }
            SessionService.stopForTest(context)
        }
        shell("input keyevent KEYCODE_WAKEUP")
        scenario?.close()
        unregister?.close()
        nm.cancel(UploadNotice.ID)
        runBlocking {
            // The notice watches the database: it stops before the database closes.
            watcher?.cancelAndJoin()
            if (::g.isInitialized) {
                clearAccountData(g.db)
                g.db.close()
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private fun notice(): Notification? = nm.activeNotifications.firstOrNull { it.id == UploadNotice.ID }?.notification

    private suspend fun openSet(): ActiveSession {
        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("ongoing notification") { nm.activeNotifications.any { it.id == SessionService.NOTIFICATION_ID } }
        return a
    }

    /** A session with one logged set (it stays queued), finished; returns when Finish has returned. */
    private suspend fun loggedAndFinished() {
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
    }

    private suspend fun holdEnded() = until("the hold's end") { g.sessions.finish.value?.holding == false }

    private fun awake(): Boolean = "mWakefulness=Awake" in shell("dumpsys power")

    private fun startActivity() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private suspend fun leave() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        until("the app left") { tracker.state.value == Presence.LEFT }
    }

    /** Every transaction, not just the first: the whole queue is gone. */
    private suspend fun clearQueue() {
        while (true) {
            val tx = g.db.getNextCrudTransaction() ?: break
            tx.complete(null)
        }
    }

    private suspend fun assertNoNoticeFor(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            assertNull("no notice 43", notice())
            delay(200)
        }
    }

    @Test
    fun theNoticeAppearsAfterTheHoldAndClearsWhenEmpty() = runBlocking<Unit> {
        startActivity()
        until("the app is shown") { tracker.state.value == Presence.VISIBLE }
        loggedAndFinished()
        leave()
        until("notice 43") { notice() != null }
        val n = notice()
        assertEquals(UploadNotice.TEXT, n?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertTrue("dismissible", n != null && n.flags and Notification.FLAG_ONGOING_EVENT == 0)
        holdEnded()
        clearQueue()
        until("notice 43 gone") { notice() == null }
    }

    @Test
    fun noNoticeWhileTheAppIsInFront() = runBlocking<Unit> {
        startActivity()
        until("the app is shown") { tracker.state.value == Presence.VISIBLE }
        loggedAndFinished()
        holdEnded()
        assertNoNoticeFor(5_000)
        assertEquals(Presence.VISIBLE, tracker.state.value)
    }

    @Test
    fun noNoticeWhenTheScreenTurnsOffInTheApp() = runBlocking<Unit> {
        startActivity()
        until("the app is shown") { tracker.state.value == Presence.VISIBLE }
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        shell("input keyevent KEYCODE_SLEEP")
        until("the screen is off") { !awake() }
        a.vm.finish()
        holdEnded()
        assertNoNoticeFor(5_000)
        // The activity may stay resumed in ambient (VISIBLE) or stop with the screen off (SCREEN_OFF, AppPresence); either way it is never LEFT.
        assertTrue("presence ${tracker.state.value}", tracker.state.value != Presence.LEFT)
    }

    @Test
    fun noNoticeBeforeTheHoldEndsWhenFinishedWhileLeft() = runBlocking<Unit> {
        startActivity()
        until("the app is shown") { tracker.state.value == Presence.VISIBLE }
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        leave()
        a.vm.finish()
        // The hold runs (one second); the app is left and rows are pending, yet nothing posts until it ends.
        while (g.sessions.finish.value?.holding == true) {
            assertNull("no notice during the hold", notice())
            delay(50)
        }
        until("notice 43 after the hold") { notice() != null }
    }

    @Test
    fun aSecondFinishPostsAgain() = runBlocking<Unit> {
        startActivity()
        until("the app is shown") { tracker.state.value == Presence.VISIBLE }
        loggedAndFinished()
        leave()
        until("the first notice") { notice() != null }
        holdEnded()
        nm.cancel(UploadNotice.ID) // dismissed; the rows stay pending
        until("the first notice is gone") { notice() == null }
        source = FakeHrSource()
        g.sessions.close()
        loggedAndFinished()
        until("the second notice") { notice() != null }
    }
}
