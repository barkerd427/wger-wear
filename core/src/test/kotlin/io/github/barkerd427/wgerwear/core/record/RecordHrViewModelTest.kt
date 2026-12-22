package io.github.barkerd427.wgerwear.core.record

import com.powersync.PowerSyncDatabase
import com.powersync.db.getLong
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.session.IDLE_AFTER
import io.github.barkerd427.wgerwear.core.session.IDLE_ANSWER
import io.github.barkerd427.wgerwear.core.session.IDLE_FINAL_WARNING
import io.github.barkerd427.wgerwear.core.session.HR_FINISH_LIMIT_MS
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import io.github.barkerd427.wgerwear.core.sync.FakeTokens
import io.github.barkerd427.wgerwear.core.sync.GymStore
import io.github.barkerd427.wgerwear.core.sync.MutableClock
import io.github.barkerd427.wgerwear.core.sync.awaitUntil
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.sync.jsonHeaders
import io.github.barkerd427.wgerwear.core.sync.wgerWatchSchema
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The talk-test recording (decision 13) against a real in-memory PowerSync database and a real
 * [HrSink] talking to a fake wger (Ktor MockEngine), like `SessionViewModelTest`: the chat guides the
 * test, the watch only records dense `kind="talk_test"` heart rate, shows a stage clock and a Stop.
 */
class RecordHrViewModelTest {
    private val zone = ZoneId.of("America/New_York")
    private val copy = TalkCopy(
        talkSafety = "Stop now and rest. If you have chest pain, call 911.",
        talkStageMinutes = 3,
        talkMaxStages = 8,
    )

    private fun at(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    private class Server {
        val uploads = mutableListOf<JsonObject>()
        val engine = MockEngine { req ->
            when {
                req.url.encodedPath == "/api/v2/measurement-category/" && req.method == HttpMethod.Get ->
                    respond("""{"results":[{"id":5,"metric_type":"heart_rate"}]}""", HttpStatusCode.OK, jsonHeaders)
                req.url.encodedPath == "/api/v2/upload-powersync-data" -> {
                    synchronized(uploads) { uploads += Json.parseToJsonElement((req.body as TextContent).text).jsonObject }
                    respond("""{"status": "ok!"}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
    }

    private class CountingHooks : RecordHooks {
        var started = 0
        var stopping = 0
        var ended = 0
        override suspend fun onStarted() { started++ }
        override suspend fun onStopping() { stopping++ }
        override fun onEnded() { ended++ }
    }

    private class Rig(
        val db: PowerSyncDatabase,
        val clock: MutableClock,
        val store: GymStore,
        val sink: HrSink,
        val server: Server,
        val gate: AccountGate,
        val syncLock: Mutex,
        val scope: CoroutineScope,
        var elapsedMs: Long = 1_000_000,
    )

    /** The published `talk_test_protocol.max_stages`. */
    private val maxStages = 8

    private fun Rig.vm(hooks: RecordHooks = RecordHooks.NONE, maxStages: Int = this@RecordHrViewModelTest.maxStages) = RecordHrViewModel(
        sink = sink, clock = clock, copy = copy, gate = gate,
        syncLock = syncLock, scope = scope, elapsed = ElapsedClock { elapsedMs }, hooks = hooks,
        maxStages = maxStages,
        tickEveryMs = null, // the tests drive tick()
    )

    private fun rig(now: Instant = at("2026-11-01T18:00:00-05:00"), test: suspend Rig.() -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val clock = MutableClock(now, zone)
        val server = Server()
        val sink = HrSink(db, HttpClient(server.engine), "http://wger.test", FakeTokens(), clock, enabled = true)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            Rig(db, clock, GymStore(db, clock, zone), sink, server, AccountGate(), Mutex(), scope).test()
        } finally {
            scope.cancel()
            db.close()
        }
    }

    private suspend fun PowerSyncDatabase.count(table: String) = get("SELECT count(*) FROM $table") { it.getLong(0)!! }

    private fun Rig.collectEvents(v: RecordHrViewModel): MutableList<RecordEvent> {
        val out = mutableListOf<RecordEvent>()
        // Undispatched: subscribed before begin() returns (begin() no longer suspends on a block check first).
        scope.launch(start = CoroutineStart.UNDISPATCHED) { v.events.collect { synchronized(out) { out += it } } }
        return out
    }

    @Test
    fun stopShowsSafetyAndEnds() = rig {
        val hooks = CountingHooks()
        val v = vm(hooks)
        v.begin()
        assertTrue(v.state.value is RecordState.Recording)
        assertEquals("the exercise starts with the recording", 1, hooks.started)
        val t = clock.now
        v.add(HrSample(t, 100))
        v.add(HrSample(t.plusSeconds(1), 101))

        v.stop()
        assertEquals(RecordState.Stopped(copy.talkSafety), v.state.value)
        assertEquals("the exercise stops before the flush", 1, hooks.stopping)
        // Ended: a later sample is not stored, a second Stop does nothing.
        v.add(HrSample(t.plusSeconds(5), 120))
        v.stop()
        assertEquals(1, hooks.stopping)
        assertEquals(0L, db.count("hr_buffer"))
        assertEquals("both seconds uploaded, nothing after the stop", 2, server.uploads.size)
        assertEquals(RecordState.Stopped(copy.talkSafety), v.state.value)
    }

    @Test
    fun endRecordsDenseTalkTestSamples() = rig {
        val v = vm()
        v.begin()
        val t0 = at("2026-11-01T18:00:00-05:00")
        // About 1 Hz from Health Services with sub-second jitter, over one minute.
        for (i in 0 until 60) {
            val jitter = (i * 137L) % 400
            v.add(HrSample(t0.plusMillis(i * 1000L + jitter), 100 + i % 20))
        }
        // Samples are stored as they arrive (one row per closed second), not only at the end.
        assertTrue("buffered during the recording: ${db.count("hr_buffer")}", db.count("hr_buffer") >= 55)
        assertTrue("nothing uploaded during the recording", server.uploads.isEmpty())

        v.stop()
        assertEquals("hr_buffer is empty after the upload", 0L, db.count("hr_buffer"))
        val data = server.uploads.map { it.getValue("data").jsonObject }
        assertTrue("at least 55 samples kept per minute at 1 Hz, got ${data.size}", data.size >= 55)
        val dates = data.map { Instant.parse(it.getValue("date").jsonPrimitive.content) }
        assertEquals("one row per second", dates.size, dates.toSet().size)
        assertTrue("whole seconds", dates.all { it.nano == 0 })
        assertEquals("each row has its own external_id", data.size, data.map { it.getValue("external_id").jsonPrimitive.content }.toSet().size)
        for (d in data) {
            val extra = Json.parseToJsonElement(d.getValue("extra_data").jsonPrimitive.content).jsonObject
            assertEquals("talk_test", extra.getValue("kind").jsonPrimitive.content)
            assertEquals("no workout session", JsonNull, extra.getValue("session"))
            assertEquals("device", d.getValue("source").jsonPrimitive.content)
        }
    }

    @Test
    fun stageVibrationEveryStageMinutes() = rig {
        val v = vm()
        val events = collectEvents(v)
        v.begin()
        val start = elapsedMs
        val stageMs = copy.talkStageMinutes * 60_000L
        suspend fun at(ms: Long) {
            elapsedMs = start + ms
            v.tick()
            yield()
        }
        fun stages() = synchronized(events) { events.filterIsInstance<RecordEvent.StageOver>().map { it.stage } }

        at(stageMs - 1_000)
        assertEquals("nothing before the first stage ends", emptyList<Int>(), stages())
        assertEquals(1, stageOf(elapsedMs - start, copy.talkStageMinutes))
        at(stageMs)
        awaitUntil(what = "stage 2") { stages() == listOf(2) }
        at(stageMs + 30_000)
        at(2 * stageMs - 1)
        assertEquals("one vibration per stage", listOf(2), stages())
        at(2 * stageMs)
        awaitUntil(what = "stage 3") { stages() == listOf(2, 3) }
        assertEquals(3, stageOf(elapsedMs - start, copy.talkStageMinutes))
        // The next wake-up is the next stage boundary.
        assertEquals(start + 3 * stageMs, v.nextDeadlineMs())
    }

    @Test
    fun accountSwitchEndsTheRecordingAndDropsEveryLaterWrite() = rig {
        val hooks = CountingHooks()
        val v = vm(hooks)
        v.begin()
        val t = clock.now
        v.add(HrSample(t, 100))
        v.add(HrSample(t.plusSeconds(1), 100))
        assertEquals(1L, db.count("hr_buffer"))
        gate.switching { endSessions ->
            endSessions()
            clearAccountData(db)
        }
        awaitUntil(what = "ended") { v.state.value == RecordState.Ended }
        assertEquals(1, hooks.ended)
        v.add(HrSample(t.plusSeconds(2), 100))
        v.add(HrSample(t.plusSeconds(3), 100))
        v.stop()
        assertEquals(0L, db.count("hr_buffer"))
        assertTrue("no HR upload under the next account's token", server.uploads.isEmpty())
        assertEquals(RecordState.Ended, v.state.value)
    }

    @Test
    fun idleRecordingPromptsThenEnds() = rig {
        // The idle end is the backstop behind the protocol cap: a cap long enough to reach it.
        val v = vm(maxStages = 20)
        val events = collectEvents(v)
        v.begin()
        val start = elapsedMs
        v.add(HrSample(clock.now, 100))
        elapsedMs = start + IDLE_AFTER.toMillis()
        v.tick()
        assertTrue("prompt after ${IDLE_AFTER.toMinutes()} min", v.state.value is RecordState.IdlePrompt)
        awaitUntil(what = "prompt event") { synchronized(events) { RecordEvent.IdlePrompt in events } }
        elapsedMs += IDLE_FINAL_WARNING.toMillis()
        v.tick()
        awaitUntil(what = "second buzz") { synchronized(events) { RecordEvent.IdleFinalWarning in events } }
        assertTrue(v.state.value is RecordState.IdlePrompt)
        elapsedMs = start + IDLE_AFTER.toMillis() + IDLE_ANSWER.toMillis()
        v.tick()
        assertEquals(RecordState.Stopped(copy.talkSafety, NOTE_IDLE_RECORDING), v.state.value)
        assertEquals("the buffered second was uploaded", 1, server.uploads.size)
    }

    @Test
    fun continueGoesBackAndRestartsTheIdleWait() = rig {
        val v = vm(maxStages = 30)
        v.begin()
        val start = elapsedMs
        elapsedMs = start + IDLE_AFTER.toMillis()
        v.tick()
        assertTrue(v.state.value is RecordState.IdlePrompt)
        v.continueRecording()
        val r = v.state.value as RecordState.Recording
        assertEquals("the stage clock keeps the recording's start", start, r.startedAtElapsedMs)
        elapsedMs += IDLE_AFTER.toMillis() - 1
        v.tick()
        assertTrue(v.state.value is RecordState.Recording)
        elapsedMs += 1
        v.tick()
        assertTrue(v.state.value is RecordState.IdlePrompt)
    }

    @Test
    fun watchEndingTheExerciseEndsTheRecording() = rig {
        val v = vm()
        v.begin()
        v.add(HrSample(clock.now, 100))
        v.endedByWatch()
        assertEquals(RecordState.Stopped(copy.talkSafety, NOTE_WATCH_ENDED_RECORDING), v.state.value)
        assertEquals(1, server.uploads.size)
        assertFalse(v.isLive())
    }

    @Test
    fun everyWrittenRowIsATalkTestRowWithoutSession() = rig {
        val v = vm()
        v.begin()
        for (i in 0 until 5) v.add(HrSample(clock.now.plusSeconds(i.toLong()), 100 + i))
        val rows = db.getAll("SELECT kind, session_id FROM hr_buffer") { it.getString(0)!! to it.getString(1) }
        assertEquals("four closed seconds", 4, rows.size)
        assertTrue("kind talk_test, no session: $rows", rows.all { it == ("talk_test" to null) })
    }

    @Test
    fun recordingEndsAtMaxStagesTimesStageMinutesPlusTwoMinutes() = rig {
        val v = vm()
        v.begin()
        val start = elapsedMs
        val capMs = (maxStages * copy.talkStageMinutes + 2) * 60_000L
        val t0 = clock.now
        val capAt = t0.plusMillis(capMs)
        elapsedMs = start + capMs - 1_000
        clock.now = capAt.minusSeconds(1)
        v.add(HrSample(capAt.minusSeconds(2), 100))
        v.add(HrSample(capAt.minusSeconds(1), 101))
        v.tick()
        assertTrue("still recording just before the cap", v.state.value is RecordState.Recording)
        assertEquals("the cap is a wake-up deadline", start + capMs, v.nextDeadlineMs())
        elapsedMs = start + capMs
        clock.now = capAt
        v.add(HrSample(capAt, 102)) // taken at or after the cap: never stored
        v.add(HrSample(capAt.plusSeconds(1), 103))
        v.tick()
        assertEquals("a completed test is saved, without the safety text", RecordState.Stopped(RECORDING_SAVED), v.state.value)
        val values = server.uploads.map { it.getValue("data").jsonObject.getValue("value").jsonPrimitive.content.toInt() }
        assertEquals("only the samples before the cap", listOf(100, 101), values)
        assertEquals(0L, db.count("hr_buffer"))
    }

    @Test
    fun heartRateUnavailableEndsTheRecordingCleanly() = rig {
        val hooks = CountingHooks()
        val v = vm(hooks)
        v.begin()
        v.endWithoutHeartRate()
        assertEquals(RecordState.Stopped(HR_UNAVAILABLE), v.state.value)
        assertTrue(HR_UNAVAILABLE.startsWith("Heart rate off"))
        assertEquals("the exercise is stopped", 1, hooks.stopping)
        assertFalse(v.isLive())
    }

    /** W-8 (T10 N3): the cap compares the sample's own time; the final batch drained after the cap end is kept. */
    @Test
    fun theCapComparesSampleTimeNotArrival() = rig {
        val capMs = (maxStages * copy.talkStageMinutes + 2) * 60_000L
        val start = clock.now
        val drained = mutableListOf<HrSample>()
        lateinit var v: RecordHrViewModel
        // Health Services' final batch arrives while the exercise stops, after the cap end.
        val hooks = object : RecordHooks {
            override suspend fun onStopping() { drained.forEach { v.add(it) } }
        }
        v = vm(hooks)
        v.begin()
        val capAt = start.plusMillis(capMs)
        drained += HrSample(capAt.minusSeconds(3), 110)
        drained += HrSample(capAt.minusSeconds(2), 111)
        drained += HrSample(capAt.plusSeconds(1), 112) // after the cap: dropped
        elapsedMs += capMs + 30_000
        clock.now = capAt.plusSeconds(30)
        v.tick()
        assertEquals(RecordState.Stopped(RECORDING_SAVED), v.state.value)
        val values = server.uploads.map { it.getValue("data").jsonObject.getValue("value").jsonPrimitive.content.toInt() }
        assertEquals("samples taken before the cap are kept, though they arrived after it", listOf(110, 111), values)
    }

    /** W-6 (T10 N1, A-M9): a hung exercise stop never holds the end; the open second is flushed and recorded regardless. */
    @Test
    fun aHungStopIsBoundedAndTheBucketStillFlushes() = rig {
        val hooks = object : RecordHooks {
            override suspend fun onStopping() { kotlinx.coroutines.awaitCancellation() }
        }
        val v = RecordHrViewModel(
            sink = sink, clock = clock, copy = copy, gate = gate,
            syncLock = syncLock, scope = scope, elapsed = ElapsedClock { elapsedMs }, hooks = hooks,
            maxStages = maxStages, tickEveryMs = null, stopLimitMs = 200,
        )
        v.begin()
        v.add(HrSample(clock.now, 100))
        v.add(HrSample(clock.now.plusSeconds(1), 101))
        val accepted = kotlinx.coroutines.withTimeout(5_000) { v.stop() }
        assertEquals(RecordState.Stopped(copy.talkSafety), v.state.value)
        assertEquals("the closed and the open second", 2, accepted)
    }

    /** W-18: the cap's stage count is the exported `talk_max_stages` (no private copy of the protocol). */
    @Test
    fun theCapUsesTheExportedMaxStages() = rig {
        val v = RecordHrViewModel(
            sink = sink, clock = clock, copy = copy.copy(talkMaxStages = 2), gate = gate,
            syncLock = syncLock, scope = scope, elapsed = ElapsedClock { elapsedMs }, tickEveryMs = null,
        )
        v.begin()
        elapsedMs += (2 * 3 + 2) * 60_000L - 1_000
        v.tick()
        assertTrue("2 stages x 3 min + 2 min: still recording", v.isLive())
        elapsedMs += 1_000
        v.tick()
        assertEquals(RecordState.Stopped(RECORDING_SAVED), v.state.value)
    }

    // ---- Task 6: the hold is told once the end's heart-rate upload returned ----------------------

    /** Records the end's hooks in the order they run; [whileStopping] runs inside `onStopping`. */
    private class StopOrderHooks(val order: MutableList<String>, val whileStopping: suspend () -> Unit = {}) : RecordHooks {
        @Volatile var told = 0
        override suspend fun onStopping() {
            order += "onStopping"
            whileStopping()
        }
        override fun afterHeartRateRecorded() {
            told++
            order += "afterHeartRateRecorded"
        }
    }

    /** Thrown by a fake server to make the sink's record itself fail (the sink keeps every Exception). */
    private class RecordFailed : Error("record failed")

    /** A sink on [answer]; the record's first request (the category read) is noted as "sink.record" in [order]. */
    private fun Rig.sinkOn(
        order: MutableList<String>? = null,
        answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { req -> okAnswer(req) },
    ) = HrSink(
        db,
        HttpClient(
            MockEngine { req ->
                if (req.url.encodedPath == "/api/v2/measurement-category/") order?.add("sink.record")
                answer(req)
            },
        ),
        "http://wger.test", FakeTokens(), clock, enabled = true,
    )

    private fun MockRequestHandleScope.okAnswer(req: HttpRequestData): HttpResponseData = when (req.url.encodedPath) {
        "/api/v2/measurement-category/" -> respond("""{"results":[{"id":5,"metric_type":"heart_rate"}]}""", HttpStatusCode.OK, jsonHeaders)
        else -> respond("""{"status": "ok!"}""", HttpStatusCode.OK, jsonHeaders)
    }

    private fun Rig.vmOn(s: HrSink, hooks: RecordHooks, stopLimitMs: Long = STOP_LIMIT_MS, finishLimitMs: Long = HR_FINISH_LIMIT_MS) = RecordHrViewModel(
        sink = s, clock = clock, copy = copy, gate = gate,
        syncLock = syncLock, scope = scope, elapsed = ElapsedClock { elapsedMs }, hooks = hooks,
        maxStages = maxStages, tickEveryMs = null, stopLimitMs = stopLimitMs, finishLimitMs = finishLimitMs,
    )

    @Test
    fun theRecordingTellsTheHoldAfterItsUpload() = rig {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val v = vmOn(sinkOn(order), StopOrderHooks(order))
        v.begin()
        v.stop()
        assertEquals(listOf("onStopping", "sink.record", "afterHeartRateRecorded"), order.toList())

        // The account changes while the exercise stops: nothing is uploaded, the hold is still told.
        val changed = Collections.synchronizedList(mutableListOf<String>())
        val w = vmOn(sinkOn(changed), StopOrderHooks(changed) { gate.switching { endSessions -> endSessions() } })
        w.begin()
        w.stop()
        assertEquals(listOf("onStopping", "afterHeartRateRecorded"), changed.toList())
    }

    @Test
    fun aStopThatTimesOutStillTellsTheHold() = rig {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val v = vmOn(sinkOn(order), StopOrderHooks(order) { awaitCancellation() }, stopLimitMs = 50)
        v.begin()
        withTimeout(5_000) { v.stop() }
        assertEquals(listOf("onStopping", "sink.record", "afterHeartRateRecorded"), order.toList())
    }

    @Test
    fun theHoldIsToldEvenWhenTheRecordingUploadFails() = rig {
        val hooks = StopOrderHooks(Collections.synchronizedList(mutableListOf()))
        val v = vmOn(sinkOn { throw RecordFailed() }, hooks)
        v.begin()
        val thrown = runCatching { v.stop() }.exceptionOrNull()
        assertTrue("stop() rethrows: $thrown", thrown is RecordFailed)
        assertEquals(1, hooks.told)
    }

    @Test
    fun theRecordingUploadIsBoundedByTime() = rig {
        // An answer that never comes.
        val hung = sinkOn { awaitCancellation() }
        val hooks = StopOrderHooks(Collections.synchronizedList(mutableListOf()))
        val v = vmOn(hung, hooks, finishLimitMs = 100)
        v.begin()
        v.add(HrSample(clock.instant(), 100))
        var began = System.nanoTime()
        withTimeout(5_000) { v.stop() }
        assertTrue("returned within 1 s", System.nanoTime() - began < 1_000_000_000L)
        assertEquals(1, hooks.told)
        assertEquals(1L, hung.pendingCount())

        // The sync lock held elsewhere (a sync run, an account switch).
        val ok = sinkOn()
        val held = StopOrderHooks(Collections.synchronizedList(mutableListOf()))
        val w = vmOn(ok, held, finishLimitMs = 100)
        w.begin()
        w.add(HrSample(clock.instant().plusSeconds(10), 100))
        syncLock.lock()
        try {
            began = System.nanoTime()
            withTimeout(5_000) { w.stop() }
            assertTrue("returned within 1 s", System.nanoTime() - began < 1_000_000_000L)
        } finally {
            syncLock.unlock()
        }
        assertEquals(1, held.told)
        assertEquals(2L, ok.pendingCount())
    }
}
