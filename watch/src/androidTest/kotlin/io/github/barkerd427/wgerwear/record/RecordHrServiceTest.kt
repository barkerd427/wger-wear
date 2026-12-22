package io.github.barkerd427.wgerwear.record

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.record.HR_UNAVAILABLE
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.session.FakeHrSource
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.github.barkerd427.wgerwear.session.FakeWger
import io.github.barkerd427.wgerwear.session.HOLD_LOCK_TAG
import io.github.barkerd427.wgerwear.session.HOLD_TEXT
import io.github.barkerd427.wgerwear.session.OK
import io.github.barkerd427.wgerwear.session.RecordingKicker
import io.github.barkerd427.wgerwear.session.RecordingWakeLocks
import io.github.barkerd427.wgerwear.session.UNAVAILABLE
import io.github.barkerd427.wgerwear.session.clearLog
import io.github.barkerd427.wgerwear.session.holdEnds
import io.github.barkerd427.wgerwear.session.ongoingText
import io.github.barkerd427.wgerwear.session.OpenResult
import io.github.barkerd427.wgerwear.session.SessionService
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.seedStrengthToday
import io.github.barkerd427.wgerwear.session.until
import io.github.barkerd427.wgerwear.work.KickFrom
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The recorder on the device with the app's wiring: a separate [Graph]; the Health Services WALK
 * exercise, the foreground service and its ongoing notification while recording; Stop, sign-out
 * and a running session all end or refuse it.
 */
@RunWith(AndroidJUnit4::class)
class RecordHrServiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "record-hr-test.db"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var g: Graph

    /** A test Graph, signed in (fix M2: the recorder refuses to open signed out) unless [signIn] is false. */
    private fun graph(signIn: Boolean = true, source: FakeHrSource? = null): Graph {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(
            context, scope, storeName = "record-hr-test-tokens", dbFilename = dbName, sessionConnect = false,
            hrSourceFactory = source?.let { s -> { _: Context -> s } },
        )
        g.uploadHold = Duration.ofSeconds(2)
        runBlocking {
            g.tokenManager.load()
            runCatching { g.tokenManager.signOut() }
            if (signIn) g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "rec")) {}
        }
        return g
    }

    @Test
    fun signedOutNothingOpens() = runBlocking<Unit> {
        graph(signIn = false)
        assertEquals(RecordOpen.SignedOut, g.recorder.open())
        assertTrue(g.recorder.active.value == null)
        assertTrue(!ongoing())
    }

    /** Fix M4: heart rate that cannot start ends the recording cleanly, saying "Heart rate off". */
    @Test
    fun heartRateStartFailureEndsTheRecordingCleanly() = runBlocking<Unit> {
        val fake = FakeHrSource().apply { failStart = true }
        graph(source = fake)
        val r = opened()
        until("ended") { r.vm.state.value == RecordState.Stopped(HR_UNAVAILABLE) }
        assertTrue(!r.hrOn.value)
        until("service stopped") { !ongoing() }
        assertTrue(!g.recorder.live())
    }

    @After
    fun tearDown() {
        runBlocking {
            if (::g.isInitialized) {
                runCatching { g.recorder.active.value?.vm?.stop() }
                runCatching { g.tokenManager.signOut() }
                runCatching { g.sessions.active.value?.vm?.finish() }
                g.sessions.cancelHoldForTest()
                g.recorder.cancelHoldForTest()
                SessionService.stopForTest(context)
                clearAccountData(g.db)
                g.db.close()
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private fun ongoing(): Boolean =
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == SessionService.NOTIFICATION_ID }

    private suspend fun opened() = (g.recorder.open() as RecordOpen.Opened).recording

    @Test
    fun recordsInTheForegroundUntilStop() = runBlocking<Unit> {
        graph()
        val r = opened()
        until("recording") { r.vm.state.value is RecordState.Recording }
        until("ongoing notification") { ongoing() }
        assertTrue(g.recorder.live())
        r.vm.stop()
        assertEquals(RecordState.Stopped(r.copy.talkSafety), r.vm.state.value)
        until("service stopped") { !ongoing() }
        until("hold ended") { !g.recorder.holding.value }
        assertTrue(!g.recorder.live())
    }

    @Test
    fun signOutEndsTheRecording() = runBlocking<Unit> {
        graph()
        val r = opened()
        until("ongoing notification") { ongoing() }
        g.signOut()
        until("ended") { r.vm.state.value == RecordState.Ended }
        until("service stopped") { !ongoing() }
        assertEquals(0L, g.db.get("SELECT count(*) FROM hr_buffer") { it.getLong(0)!! })
    }

    @Test
    fun aSessionAndARecordingNeverRunTogether() = runBlocking<Unit> {
        graph()
        seedStrengthToday(g)
        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        assertEquals(RecordOpen.Busy, g.recorder.open())
        a.vm.finish()
        g.sessions.close()
        // The session's HR upload met the fake token (wger refused it, so the app now needs a sign-in).
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "rec")) {}
        val r = opened()
        until("recording") { r.vm.state.value is RecordState.Recording }
        assertEquals("the session cannot start while recording", OpenResult.Busy, g.sessions.open())
        r.vm.stop()
    }

    // ---- Task 6: the hold after a recording's Stop ---------------------------------------------

    private lateinit var wger: FakeWger
    private lateinit var locks: RecordingWakeLocks

    /** A signed-in graph on [FakeWger] with [source], recording wake locks and kicks. */
    private fun holdGraph(source: FakeHrSource, uploadHold: Duration, permitted: ((String) -> Boolean)? = null): Graph {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        wger = FakeWger()
        g = Graph(
            context, scope, storeName = "record-hold-test-tokens", dbFilename = dbName, sessionConnect = false,
            sessionPermitted = permitted, hrSourceFactory = { source }, httpEngine = wger.engine,
        )
        g.uploadHold = uploadHold
        locks = RecordingWakeLocks(context)
        g.wakeLocks = locks
        g.kicker = RecordingKicker(context) { g.sessions.holdsConnection }
        runBlocking {
            g.tokenManager.load()
            g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "rec-hold")) {}
        }
        clearLog()
        return g
    }

    private fun holdTest(body: suspend () -> Unit) = runBlocking<Unit> {
        body()
        assertEquals("requests to paths the fake server does not know", emptyList<String>(), wger.unexpected.toList())
    }

    private suspend fun pending(): Long = g.hrSink.pendingCount()

    /** Records three seconds of heart rate (two closed seconds stored, the third flushed at Stop). */
    private suspend fun recordSome(source: FakeHrSource): ActiveRecording {
        val r = opened()
        until("recording") { r.vm.state.value is RecordState.Recording }
        until("ongoing notification") { ongoing() }
        until("WALK exercise started") { source.started == ExerciseKind.WALK }
        val t0 = Instant.ofEpochSecond(Instant.now().epochSecond)
        for (i in 0..2) source.emit(HrSample(t0.plusSeconds(i.toLong()), 100 + i))
        until("two closed seconds") { pending() >= 2L }
        return r
    }

    @Test
    fun theRecordingHoldsUntilItsRowsUpload() = holdTest {
        val source = FakeHrSource()
        holdGraph(source, Duration.ofSeconds(60))
        wger.hr.first(UNAVAILABLE).then = OK // the end's upload fails, the hold's succeeds
        val r = recordSome(source)
        r.vm.stop()
        assertEquals(HOLD_TEXT, ongoingText(context))
        assertTrue(g.recorder.holding.value)
        val lock = locks.of(HOLD_LOCK_TAG).single()
        assertTrue("the lock was taken before the text changed: ${lock.textAtAcquire}", lock.textAtAcquire != null && lock.textAtAcquire != HOLD_TEXT)
        until("service stopped", timeoutMs = 15_000) { !ongoing() }
        assertEquals(0L, pending())
        until("hold end logged", timeoutMs = 2_000) { holdEnds().isNotEmpty() }
        assertEquals("DRAINED", holdEnds().single().first)
        delay(500)
        assertEquals(1, lock.releases)
        assertTrue(!g.recorder.holding.value)
    }

    @Test
    fun aRecordingWithoutTheServiceKicksAnUploadAtStop() = holdTest {
        val source = FakeHrSource()
        holdGraph(source, Duration.ofSeconds(60), permitted = { false }) // no health permission: no foreground service
        g.db.execute("INSERT INTO manager_workoutlog (id, exercise_id, repetitions) VALUES (?, 73, 8)", listOf(uuid7(System.currentTimeMillis())))
        val r = opened()
        until("recording") { r.vm.state.value is RecordState.Recording }
        assertTrue("no foreground service", !ongoing())
        r.vm.stop()
        val kicker = g.kicker as RecordingKicker
        until("an upload was asked for at Stop", timeoutMs = 5_000) { kicker.of(KickFrom.HOLD_END).isNotEmpty() }
        assertTrue("no hold without the service", locks.of(HOLD_LOCK_TAG).isEmpty())
    }

    @Test
    fun aRecordingHoldIgnoresQueuedSets() = holdTest {
        val source = FakeHrSource()
        holdGraph(source, Duration.ofSeconds(60))
        wger.crud.then = UNAVAILABLE
        wger.hr.then = OK
        // A set queued earlier (no connection uploads it here, and the server would answer 503).
        g.db.execute("INSERT INTO manager_workoutlog (id, exercise_id, repetitions) VALUES (?, 73, 8)", listOf(uuid7(System.currentTimeMillis())))
        val r = recordSome(source)
        r.vm.stop()
        until("service stopped", timeoutMs = 15_000) { !ongoing() }
        until("hold end logged", timeoutMs = 2_000) { holdEnds().isNotEmpty() }
        assertEquals("DRAINED", holdEnds().single().first)
        assertEquals(0L, pending())
        assertTrue("the set is still queued", g.db.get("SELECT count(*) FROM ps_crud") { it.getLong(0) ?: 0L } > 0)
    }

    @Test
    fun aRecordingStopThatTimesOutStillHolds() = holdTest {
        val source = FakeHrSource()
        holdGraph(source, Duration.ofSeconds(30))
        wger.hr.then = OK
        val r = recordSome(source)
        source.hangStop = true
        val began = SystemClock.elapsedRealtime()
        val stopping = scope.async { r.vm.stop() }
        until("Syncing… at once", timeoutMs = 3_000) { ongoingText(context) == HOLD_TEXT }
        withTimeout(40_000) { stopping.await() }
        until("rows uploaded", timeoutMs = 10_000) { pending() == 0L }
        until("service stopped", timeoutMs = 35_000) { !ongoing() }
        val stoppedMs = SystemClock.elapsedRealtime() - began
        assertTrue("stopped by the bound: $stoppedMs ms", stoppedMs <= 33_000)
    }

    @Test
    fun aRecordingWithFailingHeartRateBacksOff() = holdTest {
        val source = FakeHrSource()
        holdGraph(source, Duration.ofSeconds(30))
        wger.hr.then = UNAVAILABLE
        val r = recordSome(source)
        r.vm.stop()
        until("hold ended", timeoutMs = 40_000) { holdEnds().isNotEmpty() }
        assertEquals("BOUND", holdEnds().single().first)
        delay(1_000)
        val sent = wger.hrRequests.toList()
        assertEquals("the end upload, then the hold's at about 0, 5 and 15 s: $sent", 4, sent.size)
        for ((a, b) in sent.zipWithNext().drop(1)) assertTrue("retried ${b - a} ms after the last", b - a >= 4_500)
        assertTrue(pending() > 0)
    }
}
