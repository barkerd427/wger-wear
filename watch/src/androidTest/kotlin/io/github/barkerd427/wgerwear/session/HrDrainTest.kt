package io.github.barkerd427.wgerwear.session

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.record.RecordOpen
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fix I1: Stop (talk test) and Finish (session) stop the heart-rate source first and drain what it
 * still delivers (Health Services' final batch, samples still buffered) before the collector goes,
 * so the last seconds are stored. The source here is [FakeHrSource], which delivers a final sample
 * from inside `stop()` as the real exercise's ended update does.
 */
@RunWith(AndroidJUnit4::class)
class HrDrainTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "hr-drain-test.db"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fake = FakeHrSource()
    private lateinit var g: Graph

    private fun graph(): Graph {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(context, scope, storeName = "hr-drain-test-tokens", dbFilename = dbName, sessionConnect = false, hrSourceFactory = { fake })
        g.uploadHold = Duration.ofSeconds(2)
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
                runCatching { g.tokenManager.signOut() }
                clearAccountData(g.db)
                g.db.close()
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private suspend fun seconds(): List<Long> = g.db.getAll("SELECT t FROM hr_buffer ORDER BY t") { it.getLong(0)!! / 1000 }

    @Test
    fun talkTestStopKeepsTheFinalBatch() = runBlocking<Unit> {
        graph()
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "drain")) {}
        val r = (g.recorder.open() as RecordOpen.Opened).recording
        until("recording") { r.vm.state.value is RecordState.Recording }
        until("WALK exercise started") { fake.started == ExerciseKind.WALK }
        val t0 = Instant.ofEpochSecond(Instant.now().epochSecond)
        fake.emit(HrSample(t0, 100))
        fake.emit(HrSample(t0.plusSeconds(1), 101))
        fake.emit(HrSample(t0.plusSeconds(2), 102))
        until("two closed seconds") { seconds().size == 2 }
        fake.finalSample = HrSample(t0.plusSeconds(3), 140) // the ended update's data
        r.vm.stop()
        // The upload fails here (no real account), so the rows stay to be inspected.
        val s0 = t0.epochSecond
        assertEquals(listOf(s0, s0 + 1, s0 + 2, s0 + 3), seconds())
    }

    @Test
    fun sessionFinishKeepsTheFinalBatch() = runBlocking<Unit> {
        graph()
        seedStrengthToday(g)
        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("exercise started") { fake.started == ExerciseKind.STRENGTH }
        val t0 = Instant.ofEpochSecond((Instant.now().epochSecond / 5) * 5)
        fake.emit(HrSample(t0, 100))
        fake.emit(HrSample(t0.plusSeconds(6), 110))
        until("one closed bucket") { seconds().size == 1 }
        fake.finalSample = HrSample(t0.plusSeconds(11), 140)
        a.vm.finish()
        val s0 = t0.epochSecond
        assertEquals("the final batch closed bucket +5 and was flushed as +10", listOf(s0, s0 + 5, s0 + 10), seconds())
    }

    /** W-6 (T10 N1): a stop that never returns is bounded; the session still ends, flushes and stores its HR. */
    @Test
    fun aHungStopNeverHoldsTheSessionFinish() = runBlocking<Unit> {
        graph()
        seedStrengthToday(g)
        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("exercise started") { fake.started == ExerciseKind.STRENGTH }
        val t0 = Instant.ofEpochSecond((Instant.now().epochSecond / 5) * 5)
        fake.emit(HrSample(t0, 100))
        fake.emit(HrSample(t0.plusSeconds(6), 110))
        until("one closed bucket") { seconds().size == 1 }
        fake.hangStop = true
        val began = System.nanoTime()
        withTimeout(40_000) { a.vm.finish() }
        val tookMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("bounded by the stop limit + drain: $tookMs ms", tookMs < 30_000)
        assertTrue(a.vm.state.value is SessionState.Finished)
        val s0 = t0.epochSecond
        assertEquals("the open bucket is flushed regardless", listOf(s0, s0 + 5), seconds())
    }

    /** W-6: the same for the talk-test recording's Stop. */
    @Test
    fun aHungStopNeverHoldsTheRecordingStop() = runBlocking<Unit> {
        graph()
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "drain")) {}
        val r = (g.recorder.open() as RecordOpen.Opened).recording
        until("recording") { r.vm.state.value is RecordState.Recording }
        until("WALK exercise started") { fake.started == ExerciseKind.WALK }
        val t0 = Instant.ofEpochSecond(Instant.now().epochSecond)
        fake.emit(HrSample(t0, 100))
        fake.emit(HrSample(t0.plusSeconds(1), 101))
        until("one closed second") { seconds().size == 1 }
        fake.hangStop = true
        withTimeout(40_000) { r.vm.stop() }
        assertTrue(r.vm.state.value is RecordState.Stopped)
        val s0 = t0.epochSecond
        assertEquals(listOf(s0, s0 + 1), seconds())
    }
}
