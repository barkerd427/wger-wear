package io.github.barkerd427.wgerwear.session

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.powersync.db.getLong
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.restTimer
import io.github.barkerd427.wgerwear.core.sync.BacklogScope
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.github.barkerd427.wgerwear.sync.CrudDrainer
import io.github.barkerd427.wgerwear.work.KickFrom
import io.github.barkerd427.wgerwear.work.SyncKicker
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's session wiring on the device, with a separate [Graph] (own database and token store): the
 * controller opens today's workout from the synced tables and the routine cache, the foreground
 * service shows its ongoing notification while the session runs and is gone after finish; a sign-out
 * during a session ends it before the clear; without health permissions the session runs with "Heart
 * rate off" and no foreground service; Start is idempotent. Health Services runs for real.
 */
@RunWith(AndroidJUnit4::class)
class SessionServiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dbName = "session-service-test.db"
    private lateinit var g: Graph

    /** Added to elapsedRealtime for the view model (idle tests fast-forward it). */
    @Volatile private var offsetMs = 0L

    private fun graph(permitted: ((String) -> Boolean)? = null): Graph {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(
            context, scope, storeName = "session-service-test-tokens", dbFilename = dbName, sessionConnect = false,
            sessionPermitted = permitted, elapsedClock = ElapsedClock { SystemClock.elapsedRealtime() + offsetMs },
        )
        g.uploadHold = Duration.ofSeconds(2)
        runBlocking { seedStrengthToday(g) }
        return g
    }

    @After
    fun tearDown() {
        runBlocking {
            if (::g.isInitialized) {
                g.sessions.cancelHoldForTest()
                g.recorder.cancelHoldForTest()
            }
            SessionService.stopForTest(context)
            if (::g.isInitialized) {
                clearAccountData(g.db)
                g.db.close()
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private fun ongoing(): Boolean =
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == SessionService.NOTIFICATION_ID }

    private suspend fun count(table: String) = g.db.get("SELECT count(*) FROM $table") { it.getLong(0) ?: 0L }

    private suspend fun opened(choice: HrChoice? = null) = (g.sessions.open(choice) as OpenResult.Opened).session

    @Test
    fun sessionRunsInTheForegroundUntilFinished() = runBlocking<Unit> {
        graph()
        val a = opened()
        assertEquals("Push A", a.label)
        assertEquals("Bench press", a.names[73L])
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("ongoing notification") { ongoing() }
        assertTrue(a.hrOn.value)
        val services = shell("dumpsys activity services ${context.packageName}/.session.SessionService")
        Log.i("SessionServiceTest", services.lines().filter { "isForeground" in it }.joinToString(" | ").trim())
        assertTrue("foreground with type health (0x100): $services", Regex("""isForeground=true.*types=0x0*100\b""").containsMatchIn(services))
        a.vm.logSet(a.vm.shownPage())
        assertEquals(1L, count("manager_workoutlog"))
        a.vm.finish()
        assertTrue(a.vm.state.value is SessionState.Finished)
        until("service stopped") { !ongoing() }
        until("hold ended") { g.sessions.finish.value?.holding != true }
    }

    @Test
    fun signOutEndsTheSessionBeforeTheClear() = runBlocking<Unit> {
        graph()
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("ongoing notification") { ongoing() }
        g.signOut()
        until("ended") { a.vm.state.value == SessionState.Ended }
        until("service stopped") { !ongoing() }
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        assertEquals(0L, count("manager_workoutsession"))
        assertEquals(0L, count("manager_workoutlog"))
        assertEquals(0L, count("hr_buffer"))
    }

    /** M5: no health permission -> "Heart rate off", no foreground service, the session still logs. */
    @Test
    fun withoutPermissionsTheSessionRunsWithHeartRateOff() = runBlocking<Unit> {
        graph(permitted = { false })
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        assertFalse(a.hrOn.value)
        Thread.sleep(1_000)
        assertFalse("no foreground service without a prerequisite permission", ongoing())
        a.vm.logSet(a.vm.shownPage())
        assertEquals(1L, count("manager_workoutlog"))
        a.vm.finish()
    }

    /** M6: two Start taps open one session. */
    @Test
    fun startIsIdempotent() = runBlocking<Unit> {
        graph()
        val one = async { g.sessions.open() }
        val two = async { g.sessions.open() }
        val a = (one.await() as OpenResult.Opened).session
        val b = (two.await() as OpenResult.Opened).session
        assertSame(a, b)
        until("set screen") { a.vm.state.value is SessionState.Set }
        assertEquals(1L, count("manager_workoutsession"))
        a.vm.finish()
    }

    /** Every logged set and Finish asks for an upload (USER kicks; other kicks may interleave). */
    @Test
    fun aLoggedSetAndFinishEachKick() = runBlocking<Unit> {
        graph()
        val kicks = Collections.synchronizedList(mutableListOf<KickFrom>())
        g.kicker = SyncKicker { from -> kicks += from }
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        val n0 = kicks.size
        a.vm.logSet(a.vm.shownPage())
        until("a USER kick for the set") { synchronized(kicks) { kicks.drop(n0).contains(KickFrom.USER) } }
        val n1 = kicks.size
        a.vm.finish()
        until("a USER kick for Finish") { synchronized(kicks) { kicks.drop(n1).contains(KickFrom.USER) } }
    }

    /** Pending entries only (`ELAPSED_WAKEUP #n: Alarm{...}`), not the "alarm_cancelled" history. */
    private fun ourWakeupAlarms(): Int = shell("dumpsys alarm").lines()
        .count { Regex("""ELAPSED_WAKEUP #\d+: Alarm\{""").containsMatchIn(it) && context.packageName in it }

    private fun idleNotification() =
        context.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull { it.id == IdleNotification.ID }

    /** R3 + R5: a wake-up alarm while the session runs; the idle prompt as a notification with actions. */
    @Test
    fun idlePromptUsesAWakeupAlarmAndANotification() = runBlocking<Unit> {
        graph()
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("wake-up alarm armed") { ourWakeupAlarms() > 0 }

        offsetMs += 31 * 60_000L
        g.sessions.onTick() // what the alarm's broadcast does
        assertTrue(a.vm.state.value is SessionState.IdlePrompt)
        until("idle notification") { idleNotification() != null }
        val actions = idleNotification()!!.notification.actions.map { it.title.toString() }
        assertEquals(listOf("Continue", "Finish"), actions)

        g.sessions.onIdleAction(continueSession = true)
        until("back to the set") { a.vm.state.value is SessionState.Set }
        until("notification removed") { idleNotification() == null }

        a.vm.finish()
        until("alarm cancelled") { ourWakeupAlarms() == 0 }
    }

    // ---- Task 6: the hold after Finish ---------------------------------------------------------

    private lateinit var wger: FakeWger
    private lateinit var locks: RecordingWakeLocks
    private lateinit var kicker: RecordingKicker
    private var drainer: CrudDrainer? = null
    private val connects = AtomicInteger()

    /** The heart-rate source of the next session opened. */
    @Volatile private var source = FakeHrSource()

    /**
     * A signed-in graph on [FakeWger] (own token store and database), recording wake locks and kicks,
     * with a [FakeHrSource]. [connect]: sessions "connect" through a counting no-op `connectSync`.
     */
    private fun holdGraph(
        uploadHold: Duration = Duration.ofMinutes(5),
        permitted: ((String) -> Boolean)? = null,
        connect: Boolean = false,
    ): Graph {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        wger = FakeWger()
        g = Graph(
            context, scope, storeName = "session-hold-test-tokens", dbFilename = dbName, sessionConnect = connect,
            sessionPermitted = permitted, hrSourceFactory = { source }, httpEngine = wger.engine,
        )
        g.uploadHold = uploadHold
        locks = RecordingWakeLocks(context)
        g.wakeLocks = locks
        kicker = RecordingKicker(context) { g.sessions.holdsConnection }
        g.kicker = kicker
        g.connectSync = { connects.incrementAndGet() }
        runBlocking {
            g.tokenManager.load()
            g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "hold")) {}
            seedStrengthToday(g)
        }
        clearLog()
        return g
    }

    /** Runs a hold test; its drainer always stops before tearDown closes the database. */
    private fun holdTest(body: suspend () -> Unit) = runBlocking<Unit> {
        try {
            body()
            assertEquals("requests to paths the fake server does not know", emptyList<String>(), wger.unexpected.toList())
        } finally {
            drainer?.stop()
        }
    }

    private fun startDrainer(): CrudDrainer = CrudDrainer(g).start(scope).also { drainer = it }

    private suspend fun openSet(): ActiveSession {
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("ongoing notification") { ongoing() }
        return a
    }

    /** Finish; returns the elapsed realtime just before it. */
    private suspend fun finishAt(a: ActiveSession): Long {
        val at = SystemClock.elapsedRealtime()
        a.vm.finish()
        return at
    }

    private fun foreground(): Boolean = Regex("""isForeground=true""")
        .containsMatchIn(shell("dumpsys activity services ${context.packageName}/.session.SessionService"))

    private suspend fun crudLeft(): Long = count("ps_crud")

    private suspend fun hrPending(): Long = g.hrSink.pendingCount()

    /** One closed 5 s bucket now (stored), and an open one that Finish flushes. */
    private suspend fun emitHeartRate(src: FakeHrSource) {
        until("exercise started") { src.started != null }
        val t0 = Instant.ofEpochSecond((Instant.now().epochSecond / 5) * 5)
        src.emit(HrSample(t0, 100))
        src.emit(HrSample(t0.plusSeconds(6), 110))
        until("a stored heart-rate row") { hrPending() >= 1L }
    }

    private fun holdLock(): LockRecord = locks.of(HOLD_LOCK_TAG).single()

    private fun assertPollPace(polls: List<Long>) {
        for ((a, b) in polls.zipWithNext()) assertTrue("polls ${b - a} ms apart: $polls", b - a in 900..1_500)
    }

    @Test
    fun theHeartRateIsNotRecordedUntilFinishReturns() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(3))
        source.hangStop = true // the exercise stop takes its bound (8 s) before the last bucket is flushed
        val a = openSet()
        val finishing = scope.async { a.vm.finish() }
        until("the finish state") { g.sessions.finish.value != null }
        assertFalse("the end screen must not tell uploaded yet", requireNotNull(g.sessions.finish.value).hrRecorded)
        finishing.await()
        until("heart rate recorded") { g.sessions.finish.value?.hrRecorded == true }
    }

    @Test
    fun withoutHeartRateTheFinishStateIsRecordedAtOnce() = holdTest {
        holdGraph(permitted = { false })
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        a.vm.finish()
        assertTrue(requireNotNull(g.sessions.finish.value).hrRecorded)
    }

    @Test
    fun theServiceStaysForegroundAfterFinishWhileRowsAreQueued() = holdTest {
        holdGraph()
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        delay(3_000)
        assertTrue("still foreground 3 s after Finish", ongoing() && foreground())
        assertEquals(HOLD_TEXT, ongoingText(context))
        assertEquals(true, g.sessions.finish.value?.holding)
        assertTrue(crudLeft() > 0)
    }

    /** A bounded hold: CRUD answers 503, so the set never drains and the hold ends at its 3 s bound. */
    private suspend fun boundRun(): Long {
        holdGraph(uploadHold = Duration.ofSeconds(3))
        wger.crud.then = UNAVAILABLE
        startDrainer()
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        return finishAt(a)
    }

    @Test
    fun theHoldHoldsAWakeLockUntilItEnds() = holdTest {
        val finishedAt = boundRun()
        val lock = holdLock()
        assertEquals(33_000L, lock.timeoutMs)
        assertEquals("taken before the text changed", "Workout in progress", lock.textAtAcquire)
        assertEquals(HOLD_TEXT, ongoingText(context))
        delay((finishedAt + 2_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        assertNull("still held 2 s after Finish", lock.releasedAtMs)
        until("lock released") { lock.releasedAtMs != null }
        val released = requireNotNull(lock.releasedAtMs)
        assertTrue("released ${released - finishedAt} ms after Finish", released - finishedAt <= 5_000)
        val kick = kicker.of(KickFrom.HOLD_END).single()
        assertTrue("the HOLD_END kick came before the release", kick.atMs <= released)
        until("service stopped", timeoutMs = 1_000) { !ongoing() }
        delay(500)
        assertEquals(1, lock.releases)
    }

    @Test
    fun theHoldLogsEachPoll() = holdTest {
        val finishedAt = boundRun()
        until("hold ended") { holdEnds().isNotEmpty() }
        val polls = pollTimes()
        assertTrue("polls: $polls", polls.size >= 2)
        assertTrue("first poll ${polls.first() - finishedAt} ms after Finish", polls.first() - finishedAt <= 1_500)
        assertPollPace(polls)
    }

    @Test
    fun theHoldLogsWhyItEnded() = holdTest {
        val finishedAt = boundRun()
        until("service stopped") { !ongoing() }
        val stoppedSeen = SystemClock.elapsedRealtime()
        until("hold end logged", timeoutMs = 2_000) { holdEnds().isNotEmpty() }
        val (reason, at) = holdEnds().single()
        assertEquals("BOUND", reason)
        assertTrue("logged at $at between Finish $finishedAt and the stop $stoppedSeen", at in finishedAt..stoppedSeen)

        // A drained run: CRUD now answers 200, a second session's rows upload.
        clearLog()
        wger.crud.then = OK
        until("old rows drained") { crudLeft() == 0L }
        source = FakeHrSource()
        val b = openSet()
        b.vm.logSet(b.vm.shownPage())
        b.vm.finish()
        until("hold ended", timeoutMs = 15_000) { holdEnds().isNotEmpty() }
        assertEquals("DRAINED", holdEnds().single().first)
        assertTrue(appLog().any { "hold end DRAINED at " in it })
    }

    @Test
    fun thePollKeepsItsPaceWhileAnHrAttemptIsSlow() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(15))
        wger.crud.then = UNAVAILABLE
        wger.hr.then = Reply(503, "", delayMs = 3_000)
        startDrainer()
        val a = openSet()
        emitHeartRate(source)
        a.vm.finish()
        until("hold ended", timeoutMs = 30_000) { holdEnds().isNotEmpty() }
        assertEquals("BOUND", holdEnds().single().first)
        val polls = pollTimes()
        assertTrue("polls: ${polls.size}", polls.size >= 12)
        assertPollPace(polls)
        assertTrue("measurement requests: ${wger.hrRequests.size}", wger.hrRequests.size >= 2)
        assertTrue(hrPending() > 0)
    }

    @Test
    fun aPollThatThrowsKeepsHolding() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60))
        wger.crud.then = OK
        val calls = AtomicInteger()
        val real = g.scopeWaiting
        g.scopeWaiting = { scope ->
            val n = calls.incrementAndGet()
            if (n == 2 || n == 3) throw IllegalStateException("poll secret $n")
            real(scope)
        }
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("three polls") { calls.get() >= 3 }
        startDrainer() // the set drains only after the failed polls
        until("hold ended", timeoutMs = 15_000) { holdEnds().isNotEmpty() }
        assertEquals("DRAINED", holdEnds().single().first)
        val log = appLog()
        assertEquals(2, log.count { "hold poll failed IllegalStateException" in it })
        assertTrue("no other text of the exception", log.none { "poll secret" in it })
        assertPollPace(pollTimes())
        until("service stopped") { !ongoing() }
        delay(500)
        assertEquals(1, holdLock().releases)
    }

    @Test
    fun aFailingPollStillEndsByTheBound() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(3))
        g.scopeWaiting = { throw IllegalStateException("always") }
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        val finishedAt = finishAt(a)
        until("hold ended") { holdEnds().isNotEmpty() }
        val (reason, at) = holdEnds().single()
        assertEquals("BOUND", reason)
        assertTrue("ended ${at - finishedAt} ms after Finish", at - finishedAt <= 5_000)
        until("service stopped") { !ongoing() }
        delay(500)
        assertEquals(1, holdLock().releases)
    }

    @Test
    fun aHangingPollReadStillEndsByTheBound() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(2))
        g.scopeWaiting = { awaitCancellation() } // the read never returns
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        val finishedAt = finishAt(a)
        until("hold ended", timeoutMs = 8_000) { holdEnds().isNotEmpty() }
        val (reason, at) = holdEnds().single()
        assertEquals("BOUND", reason)
        assertTrue("ended ${at - finishedAt} ms after Finish", at - finishedAt <= 5_000)
        until("service stopped") { !ongoing() }
        delay(500)
        assertEquals(1, holdLock().releases)
        assertTrue("the set stays queued", crudLeft() > 0)
    }

    @Test
    fun aHangingEndStepStillStopsTheService() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(2))
        g.holdStepLimit = Duration.ofMillis(500)
        g.kicker = SyncKicker { if (it == KickFrom.HOLD_END) awaitCancellation() }
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        finishAt(a)
        until("service stopped", timeoutMs = 8_000) { !ongoing() }
        until("hold ended", timeoutMs = 3_000) { holdEnds().isNotEmpty() }
        delay(500)
        assertEquals(1, holdLock().releases)
        assertTrue("the set stays queued", crudLeft() > 0)
    }

    @Test
    fun aCancelledHoldRunsItsEndStepsOnce() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60), connect = true)
        wger.crud.then = UNAVAILABLE
        startDrainer()
        val a = openSet()
        assertTrue("the session connected", connects.get() >= 1)
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("holding") { g.sessions.finish.value?.holding == true }
        delay(1_500)
        g.sessions.cancelHoldForTest()
        until("hold end logged", timeoutMs = 2_000) { holdEnds().isNotEmpty() }
        delay(500)
        assertEquals(listOf("ERROR"), holdEnds().map { it.first })
        assertFalse(g.sessions.holdsConnection)
        assertEquals("a set is pending", 1, kicker.of(KickFrom.HOLD_END).size)
        until("service stopped") { !ongoing() }
        assertEquals(1, holdLock().releases)
        assertEquals(false, requireNotNull(g.sessions.finish.value).holding)
    }

    @Test
    fun theHoldReleasesItsWakeLockOnAnAccountChange() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60))
        wger.crud.then = UNAVAILABLE
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("holding") { g.sessions.finish.value?.holding == true }
        delay(1_500)
        val changedAt = SystemClock.elapsedRealtime()
        g.accountGate.switching { endSessions -> endSessions() }
        until("hold ended", timeoutMs = 3_000) { holdEnds().isNotEmpty() }
        val (reason, at) = holdEnds().single()
        assertEquals("ACCOUNT", reason)
        assertTrue("at the next poll: ${at - changedAt} ms", at - changedAt <= 1_500)
        until("service stopped") { !ongoing() }
        delay(500)
        assertEquals(1, holdLock().releases)
    }

    @Test
    fun theHoldEndsWhenSignInIsNeeded() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60))
        wger.crud.then = UNAVAILABLE
        startDrainer()
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("holding") { g.sessions.finish.value?.holding == true }
        delay(1_500)
        g.tokenManager.needsSignIn()
        until("service stopped", timeoutMs = 3_000) { !ongoing() }
        until("hold end logged", timeoutMs = 2_000) { holdEnds().isNotEmpty() }
        assertEquals("SIGN_IN", holdEnds().single().first)
        delay(500)
        assertEquals(1, holdLock().releases)
        assertTrue("the set is still queued", count("manager_workoutlog") == 1L && crudLeft() > 0)
    }

    @Test
    fun aSessionWithoutTheServiceTakesNoHoldLock() = holdTest {
        holdGraph(permitted = { false })
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        delay(1_500)
        assertTrue(locks.of(HOLD_LOCK_TAG).isEmpty())
    }

    @Test
    fun aLoggedSetTakesAShortUploadLock() = holdTest {
        holdGraph(connect = true)
        g.setUploadLock = Duration.ofSeconds(25)
        wger.crud.then = OK
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        until("set upload lock") { locks.of(SET_UPLOAD_LOCK_TAG).isNotEmpty() }
        delay(2_000)
        val drainStart = SystemClock.elapsedRealtime()
        startDrainer()
        val lock = locks.of(SET_UPLOAD_LOCK_TAG).single()
        until("set upload lock released") { lock.releasedAtMs != null }
        val released = requireNotNull(lock.releasedAtMs)
        assertEquals(0L, crudLeft())
        assertEquals(25_000L, lock.timeoutMs)
        assertTrue("released after the entries left (the drainer started at $drainStart)", released >= drainStart)
        assertTrue("well before 25 s: ${released - lock.acquiredAtMs} ms", released - lock.acquiredAtMs < 10_000)
        delay(500)
        assertEquals(1, lock.releases)
    }

    @Test
    fun aSetUploadLockNeverOutlivesItsBound() = holdTest {
        holdGraph(connect = true)
        g.setUploadLock = Duration.ofSeconds(2)
        val a = openSet()
        assertTrue(g.sessions.holdsConnection)
        a.vm.logSet(a.vm.shownPage())
        until("set upload lock") { locks.of(SET_UPLOAD_LOCK_TAG).isNotEmpty() }
        val lock = locks.of(SET_UPLOAD_LOCK_TAG).single()
        until("set upload lock released", timeoutMs = 5_000) { lock.releasedAtMs != null }
        val heldMs = requireNotNull(lock.releasedAtMs) - lock.acquiredAtMs
        assertTrue("held $heldMs ms", heldMs in 2_000..3_000)
        delay(500)
        assertEquals(1, lock.releases)
        assertTrue("the set is still queued", crudLeft() > 0)
    }

    @Test
    fun aSetUploadLockWithoutAConnectionWaitsOnlyForHeartRate() = holdTest {
        holdGraph(connect = false)
        wger.hr.then = OK
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        until("set upload lock") { locks.of(SET_UPLOAD_LOCK_TAG).isNotEmpty() }
        val lock = locks.of(SET_UPLOAD_LOCK_TAG).single()
        until("set upload lock released", timeoutMs = 5_000) { lock.releasedAtMs != null }
        val heldMs = requireNotNull(lock.releasedAtMs) - lock.acquiredAtMs
        assertTrue("held $heldMs ms", heldMs < 2_000)
        assertTrue("the set is still queued (no connection)", crudLeft() > 0)
    }

    @Test
    fun theOngoingTextChangesWithoutANewStart() = runBlocking<Unit> {
        grantSessionPermissions(context)
        val token = SessionService.start(context, Ongoing("Text test", SystemClock.elapsedRealtime(), "Before"))
        until("ongoing") { ongoingText(context) == "Before" }
        until("foreground") { SessionService.isForeground(token) }
        val n = SessionService.startCommands.get()
        assertTrue(SessionService.update(context, token, "After"))
        until("text changed") { ongoingText(context) == "After" }
        delay(500)
        assertEquals("no new start", n, SessionService.startCommands.get())
        SessionService.stop(context, token)
        until("service stopped") { !ongoing() }
    }

    @Test
    fun aSessionWithoutTheServiceHasNoHoldAndNoNotification() = holdTest {
        holdGraph(permitted = { false })
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("HOLD_END and USER kicks") { kicker.of(KickFrom.HOLD_END).isNotEmpty() && kicker.of(KickFrom.USER).isNotEmpty() }
        delay(1_000)
        assertFalse(ongoing())
        // The session never started the service, so it holds no owner token (0).
        assertFalse(SessionService.update(context, 0L, HOLD_TEXT))
        assertEquals(false, requireNotNull(g.sessions.finish.value).holding)
    }

    @Test
    fun aStaleHoldEndDoesNotStopANewerSession() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(15))
        wger.crud.then = UNAVAILABLE
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("holding") { g.sessions.finish.value?.holding == true }
        source = FakeHrSource()
        val b = openSet()
        assertTrue(a.crudAfter < b.crudAfter)
        val hold1 = g.sessions.holdScope() as BacklogScope.Workout
        assertEquals(a.vm.sessionId, hold1.sessionId)
        assertEquals(b.crudAfter, hold1.crudUpTo)
        until("hold 1 ended", timeoutMs = 20_000) { holdEnds().isNotEmpty() }
        assertEquals("BOUND", holdEnds().single().first)
        delay(1_000)
        assertTrue("session 2's service is still foreground", ongoing() && foreground())
        assertFalse(b.vm.state.value.isOver())
    }

    @Test
    fun anOlderBacklogDoesNotExtendTheHold() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60))
        wger.hr.then = UNAVAILABLE
        wger.crud.then = OK
        val older = Instant.now().minusSeconds(3_600)
        for (i in 0 until 3) g.hrSink.buffer("A", "workout", HrSample(older.plusSeconds(i * 5L), 100))
        startDrainer()
        val b = openSet()
        b.vm.logSet(b.vm.shownPage())
        b.vm.finish()
        until("hold ended", timeoutMs = 15_000) { holdEnds().isNotEmpty() }
        val (reason, at) = holdEnds().single()
        assertEquals("DRAINED", reason)
        val drainedAt = requireNotNull(drainer).drainedAtMs
        assertTrue("ended ${at - drainedAt} ms after B's rows drained", drainedAt > 0 && at - drainedAt <= 5_000)
        assertEquals(3L, g.db.get("SELECT count(*) FROM hr_buffer WHERE session_id = 'A' AND status = 'pending'") { it.getLong(0) ?: 0L })
        assertTrue(kicker.of(KickFrom.HOLD_END).isNotEmpty())
    }

    @Test
    fun theHoldRetriesTheHeartRateUpload() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60))
        wger.crud.then = OK
        wger.hr.first(UNAVAILABLE, UNAVAILABLE).then = OK
        startDrainer()
        val a = openSet()
        emitHeartRate(source)
        val finishedAt = finishAt(a)
        until("hold ended", timeoutMs = 40_000) { holdEnds().isNotEmpty() }
        val (reason, at) = holdEnds().single()
        assertEquals("DRAINED", reason)
        assertTrue("before the bound: ${at - finishedAt} ms", at - finishedAt < 60_000)
        assertEquals(0L, hrPending())
        assertEquals(0L, crudLeft())
        assertTrue("failed twice, then sent", wger.hrRequests.size >= 3)
        assertTrue("nothing pending: no HOLD_END kick", kicker.of(KickFrom.HOLD_END).isEmpty())
    }

    @Test
    fun aLoggedSetUploadsHeartRateDuringTheSession() = holdTest {
        holdGraph()
        wger.hr.then = OK
        val a = openSet()
        val sessionId = requireNotNull(a.vm.sessionId)
        val t0 = Instant.now().minusSeconds(60)
        for (i in 0 until 3) g.hrSink.buffer(sessionId, "workout", HrSample(t0.plusSeconds(i * 5L), 100))
        assertEquals(3L, hrPending())
        a.vm.logSet(a.vm.shownPage())
        until("heart rate uploaded") { hrPending() == 0L }
        assertFalse("while the session runs", a.vm.state.value.isOver())
        assertTrue("only requests, no job ran", kicker.kicks.all { it.from == KickFrom.USER })
    }

    @Test
    fun theFinishBaselineIsTakenBeforeTheHold() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(60))
        wger.crud.first(Reply(200, """{"error": "x"}""")).then = OK
        wger.hr.first(Reply(200, """{"error": "x"}""")).then = OK
        startDrainer()
        val a = openSet()
        until("one CRUD row parked") { g.rejectedUploads.count() == 1L }
        emitHeartRate(source)
        a.vm.finish()
        val f = requireNotNull(g.sessions.finish.value)
        assertEquals(1L, f.rejectedAtFinish)
        assertEquals(0L, f.hrRefusedAtFinish)
        until("hold ended", timeoutMs = 20_000) { g.sessions.finish.value?.holding == false }
        assertEquals(1L, g.backlog.read().hrRefused)
    }

    @Test
    fun theHoldEndReleasesTheConnectionFirst() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(2), connect = true)
        wger.crud.then = UNAVAILABLE
        val a = openSet()
        assertTrue(g.sessions.holdsConnection)
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("HOLD_END kick", timeoutMs = 8_000) { kicker.of(KickFrom.HOLD_END).isNotEmpty() }
        val kick = kicker.of(KickFrom.HOLD_END).single()
        assertFalse("the connection was released before the kick", kick.holdsConnection)
        assertTrue("the service was still foreground at the kick", kick.ongoing)
        until("service stopped") { !ongoing() }
    }

    /** Review fix: a step that throws a cancellation (a callee's timeout, a cancelled future) skips nothing after it. */
    @Test
    fun aCancellationInAnEndStepStillStopsAndReleases() = holdTest {
        holdGraph(uploadHold = Duration.ofSeconds(2))
        wger.crud.then = UNAVAILABLE
        val kicked = AtomicInteger()
        g.kicker = SyncKicker { from ->
            if (from == KickFrom.HOLD_END) {
                kicked.incrementAndGet()
                throw CancellationException("kick cancelled")
            }
        }
        val a = openSet()
        a.vm.logSet(a.vm.shownPage())
        a.vm.finish()
        until("HOLD_END kick", timeoutMs = 8_000) { kicked.get() == 1 }
        until("service stopped", timeoutMs = 3_000) { !ongoing() }
        until("hold end logged", timeoutMs = 2_000) { holdEnds().isNotEmpty() }
        assertEquals("BOUND", holdEnds().single().first)
        delay(500)
        assertEquals(1, holdLock().releases)
        assertEquals(false, requireNotNull(g.sessions.finish.value).holding)
    }

    // ---- 0.2.2 Task 5: the rest wake lock while editing ------------------------------------------

    /** Exactly one rest lock is held: the latest one. */
    private fun oneRestLockHeld(): Boolean {
        val rest = locks.of(REST_LOCK)
        return rest.isNotEmpty() && rest.last().releasedAtMs == null && rest.count { it.releasedAtMs == null } == 1
    }

    @Test
    fun anEditDuringARestKeepsTheRestLock() = runBlocking<Unit> {
        graph()
        clearAccountData(g.db)
        seedThreeExercisesToday(g)
        locks = RecordingWakeLocks(context)
        g.wakeLocks = locks
        val a = opened()
        until("set screen") { a.vm.state.value is SessionState.Set }
        a.vm.logSet(a.vm.shownPage())
        until("rest") { a.vm.state.value is SessionState.Rest }
        until("the rest lock after log") { oneRestLockHeld() }
        val logId = g.db.get("SELECT id FROM manager_workoutlog") { requireNotNull(it.getString(0)) }
        a.vm.openEdit(0, logId)
        assertTrue(a.vm.state.value is SessionState.EditSet)
        until("the rest lock after openEdit") { oneRestLockHeld() }
        a.vm.adjustEdit(Field.WEIGHT, 1)
        until("the rest lock after an adjust") { oneRestLockHeld() }
        a.vm.adjustEdit(Field.REPS, 1)
        until("the rest lock after a second adjust") { oneRestLockHeld() }
        assertTrue("still editing", a.vm.state.value is SessionState.EditSet)

        offsetMs += 121_000L
        g.sessions.onTick() // the rest runs out under the edit
        until("the rest ended") { a.vm.state.value.restTimer() == null }
        a.vm.cancelEdit()
        until("the set face") { a.vm.state.value is SessionState.Set }
        until("every rest lock released") { locks.of(REST_LOCK).all { it.releasedAtMs != null } }
        assertTrue(locks.of(REST_LOCK).isNotEmpty())
        a.vm.finish()
    }

    private companion object {
        const val REST_LOCK = "wger-wear:rest"
    }
}
