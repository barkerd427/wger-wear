package io.github.barkerd427.wgerwear.core.session

import com.powersync.PowerSyncDatabase
import com.powersync.db.getDoubleOptional
import com.powersync.db.getLong
import com.powersync.db.getLongOptional
import com.powersync.db.getString
import com.powersync.db.getStringOptional
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import io.github.barkerd427.wgerwear.core.sync.FakeTokens
import io.github.barkerd427.wgerwear.core.sync.GymStore
import io.github.barkerd427.wgerwear.core.session.SessionHooks
import io.github.barkerd427.wgerwear.core.sync.MutableClock
import io.github.barkerd427.wgerwear.core.sync.Step
import io.github.barkerd427.wgerwear.core.sync.ENDED_IDLE
import io.github.barkerd427.wgerwear.core.sync.awaitUntil
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.sync.jsonHeaders
import io.github.barkerd427.wgerwear.core.sync.wgerWatchSchema
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import java.time.Instant
import java.util.Collections
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session state machine against a real in-memory PowerSync database, the real [GymStore] and a
 * real [HrSink] talking to a fake wger (Ktor MockEngine). Runs on the JVM in `:core` (see
 * docs/architecture.md, "Session"): the Android PowerSync driver cannot run under Robolectric.
 */
class SessionViewModelTest {
    private val zone = ZoneId.of("America/New_York")
    private fun at(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    private fun target(
        reps: Double? = 8.0, repsUnit: Int? = 1, weight: Double? = 60.0, maxWeight: Double? = null,
        unit: Int? = 1, rir: Double? = 2.0, restS: Int? = 120,
    ) = SetTarget(reps, repsUnit, weight, maxWeight, unit, rir, restS)

    private fun entry(id: Long = 300, exerciseId: Long = 73, sets: Int = 3, target: SetTarget = target(), comment: String = "") =
        SlotEntryPlan(id, exerciseId, 0, "normal", sets, target, comment)

    private fun strengthDay(vararg entries: SlotEntryPlan = arrayOf(entry())) = DayPlan(
        routineId = 7, dayId = 21, iteration = 2, date = LocalDate.parse("2026-11-01"), label = "Push A",
        isRest = false, description = "", entries = entries.toList(),
    )

    private val walkDay = DayPlan(
        routineId = 7, dayId = 22, iteration = 2, date = LocalDate.parse("2026-11-01"), label = "Zone 2 walk",
        isRest = false, description = "",
        entries = listOf(entry(id = 400, exerciseId = 90, sets = 1, target = target(reps = 30.0, repsUnit = 4, weight = null, rir = null), comment = "Heart rate 120–135 bpm, never above 150 bpm")),
    )

    /** Fake wger for the HR queue: the heart_rate category and the PowerSync upload endpoint. */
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

    private class Rig(
        val db: PowerSyncDatabase,
        val clock: MutableClock,
        val store: GymStore,
        val sink: HrSink,
        val server: Server,
        val gate: AccountGate,
        val syncLock: Mutex,
        val scope: CoroutineScope,
        var elapsedMs: Long = 0,
    )

    /** Counts the app hooks a view model calls. */
    private class CountingHooks : SessionHooks {
        var started = 0
        var finished = 0
        var ended = 0
        val queued = mutableListOf<String>()
        override suspend fun onStarted(sessionId: String, kind: ExerciseKind) { started++ }
        override suspend fun onFinished(sessionId: String) { finished++ }
        override fun onEnded() { ended++ }
        override fun onQueued(sessionId: String) { queued += sessionId }
    }

    private fun Rig.vm(
        hr: SessionHr? = SessionHr(sink, gate, gate.epoch.value, syncLock),
        hooks: SessionHooks = SessionHooks.NONE,
    ) = SessionViewModel(
        store = store, hr = hr, clock = clock, gate = gate,
        scope = scope, elapsed = ElapsedClock { elapsedMs }, hooks = hooks,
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

    private suspend fun SessionViewModel.awaitState(what: String, cond: (SessionState) -> Boolean) =
        awaitUntil(what = what) { cond(state.value) }.let { state.value }

    @Test
    fun beginWithAnOldWatchLineOpensTheSetScreen() = rig {
        // Documentation test: the view model never read the description, so this passes before and after
        // the removal. The real proof that the old line is ignored is the instrumented TileStartTest.
        val day = strengthDay().copy(description = "[coach-plan:7] [coach-watch rir_min=2 check=1 kid=1]\nCoach note")
        val v = vm()
        v.begin(day, ExerciseKind.STRENGTH)
        val s = v.awaitState("set") { it !is SessionState.Idle }
        assertTrue("opens the set screen, not a check or a refusal: $s", s is SessionState.Set)
        assertEquals(1L, db.count("manager_workoutsession"))
    }

    @Test
    fun sessionStatesCannotWarnOrBlock() {
        // Exhaustive: adding a state back makes this `when` fail to compile.
        fun kind(s: SessionState): String = when (s) {
            SessionState.Idle -> "idle"
            is SessionState.Set -> "set"
            is SessionState.ExerciseDone -> "exercisedone"
            is SessionState.Rest -> "rest"
            is SessionState.Timed -> "timed"
            is SessionState.AllDone -> "alldone"
            is SessionState.EditSet -> "editset"
            is SessionState.IdlePrompt -> "prompt"
            SessionState.DoneToday -> "done"
            is SessionState.Finished -> "finished"
            SessionState.Ended -> "ended"
        }
        assertEquals("idle", kind(SessionState.Idle))
    }

    // ---- sets, warnings, rest ----------------------------------------------------------------

    private suspend fun PowerSyncDatabase.logs() = getAll(
        "SELECT id, repetitions, repetitions_unit_id, weight, weight_unit_id, rir, slot_entry_id FROM manager_workoutlog",
    ) { c ->
        mapOf(
            "id" to c.getString("id"), "reps" to c.getDoubleOptional("repetitions"), "reps_unit" to c.getLongOptional("repetitions_unit_id"),
            "weight" to c.getDoubleOptional("weight"), "weight_unit" to c.getLongOptional("weight_unit_id"),
            "rir" to c.getDoubleOptional("rir"), "slot" to c.getLongOptional("slot_entry_id"),
        )
    }

    @Test
    fun aSetAboveEveryTargetIsLoggedAtOnce() = rig {
        // A plan with a cap and a prescribed weight; the person logs heavier and with RIR 0 under a floor of 2.
        val v = vm()
        v.begin(strengthDay(entry(target = target(weight = 60.0, maxWeight = 65.0, rir = 2.0))), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.WEIGHT, 4) // 60 + 4 x 2.5 = 70 kg, above the 65 kg cap
        v.adjust(v.shown(), Field.RIR, -2) // RIR 0, below the floor
        v.logSet(v.shown())
        assertTrue(v.state.value is SessionState.Rest)
        val log = db.logs().single()
        assertEquals(70.0, log["weight"] as Double, 1e-9)
        assertEquals(0.0, log["rir"] as Double, 1e-9)
    }

    @Test
    fun crownStepsFollowTheFocusedFieldAndUnit() = rig {
        val v = vm()
        v.begin(strengthDay(entry(target = target(weight = 135.0, unit = 2, rir = 3.0))), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.WEIGHT, 1)
        assertEquals("5 lb step", 140.0, (v.state.value as SessionState.Set).weight)
        v.adjust(v.shown(), Field.REPS, -3)
        assertEquals(5.0, (v.state.value as SessionState.Set).reps)
        v.adjust(v.shown(), Field.RIR, 9)
        assertEquals("RIR stops at 5", 5.0, (v.state.value as SessionState.Set).rir)
        v.adjust(v.shown(), Field.RIR, -20)
        assertEquals("RIR stops at 0", 0.0, (v.state.value as SessionState.Set).rir)
    }

    @Test
    fun restUsesEntryRestElse90() = rig {
        val withRest = vm()
        withRest.begin(strengthDay(entry(target = target(restS = 120))), ExerciseKind.STRENGTH)
        withRest.awaitState("set") { it is SessionState.Set }
        elapsedMs = 10_000
        withRest.logSet(withRest.shown())
        (withRest.state.value as SessionState.Rest).let {
            assertEquals(130_000L, it.endsAtElapsedMs)
            assertEquals(120, it.seconds)
            assertEquals(false, it.defaulted)
        }
        withRest.skipRest()
        withRest.finish()

        clock.now = clock.now.plusSeconds(6 * 3600) // a new session
        val noRest = vm()
        noRest.begin(strengthDay(entry(id = 301, target = target(restS = null))), ExerciseKind.STRENGTH)
        noRest.awaitState("set") { it is SessionState.Set }
        noRest.logSet(noRest.shown())
        (noRest.state.value as SessionState.Rest).let {
            assertEquals(100_000L, it.endsAtElapsedMs)
            assertEquals(90, it.seconds)
            assertEquals(true, it.defaulted)
        }
        noRest.skipRest()
        assertEquals(2, (noRest.awaitState("set 2") { (it as? SessionState.Set)?.step?.setIndex == 2 } as SessionState.Set).step.setIndex)
    }

    @Test
    fun timedDayLogsWholeMinutesUnit4() = rig {
        val v = vm()
        elapsedMs = 1_000
        v.begin(walkDay, ExerciseKind.WALK)
        assertEquals(
            SessionState.Timed(ExerciseKind.WALK, plannedMinutes = 30, zoneText = "Heart rate 120–135 bpm, never above 150 bpm", startedAtElapsedMs = 1_000),
            v.state.value,
        )
        elapsedMs = 1_000 + (12 * 60 + 40) * 1000L // 12 min 40 s
        clock.now = clock.now.plusSeconds(12 * 60 + 40)
        v.finish()
        val log = db.logs().single()
        assertEquals(12.0, log["reps"])
        assertEquals(4L, log["reps_unit"])
        assertNull(log["weight"])
        assertEquals(400L, log["slot"])
        assertEquals(SessionState.Finished(), v.state.value)
        val end = db.get("SELECT datetime_end FROM manager_workoutsession") { it.getStringOptional("datetime_end") ?: "" }
        assertEquals(clock.now.toString(), end)
    }

    @Test
    fun sessionHrKeepsTheLastValidReadingWithItsTime() = rig {
        val hr = SessionHr(sink, gate, gate.epoch.value, syncLock)
        val t = at("2026-11-24T18:00:00Z")
        hr.add(HrSample(t, 112))
        hr.add(HrSample(t.plusSeconds(2), 0))
        assertEquals(HrReading(112, t), hr.reading.value)
        assertEquals(112, hr.bpm.value)
    }

    @Test
    fun finishRecordsWorkoutHrWithSessionId() = rig(now = at("2026-11-01T18:00:00-05:00")) {
        val hr = SessionHr(sink, gate, gate.epoch.value, syncLock)
        val v = vm(hr = hr)
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val sessionId = v.sessionId!!
        val t = at("2026-11-01T18:00:00-05:00")
        hr.add(HrSample(t, 100))
        hr.add(HrSample(t.plusSeconds(2), 110)) // bucket 1: median 105
        hr.add(HrSample(t.plusSeconds(6), 120)) // closes bucket 1, opens bucket 2 (still open)
        assertEquals("one closed bucket buffered", 1L, db.count("hr_buffer"))
        assertEquals(120, hr.bpm.value)
        assertTrue("nothing uploaded during the session", server.uploads.isEmpty())

        v.finish()
        // The open bucket was flushed into the buffer before record() uploaded everything.
        assertEquals(0L, db.count("hr_buffer"))
        assertEquals(2, server.uploads.size)
        val data = server.uploads.map { it.getValue("data").jsonObject }
        assertEquals(listOf(105L, 120L), data.map { it.getValue("value").jsonPrimitive.content.toLong() })
        assertEquals(listOf(t.toString(), t.plusSeconds(5).toString()), data.map { it.getValue("date").jsonPrimitive.content })
        for (d in data) {
            val extra = Json.parseToJsonElement(d.getValue("extra_data").jsonPrimitive.content).jsonObject
            assertEquals(sessionId, extra.getValue("session").jsonPrimitive.content)
            assertEquals("workout", extra.getValue("kind").jsonPrimitive.content)
            assertEquals("device", d.getValue("source").jsonPrimitive.content)
        }
    }

    @Test
    fun stepAdvancesWhenPhoneLogArrives() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        val first = v.awaitState("set 1") { it is SessionState.Set } as SessionState.Set
        assertEquals(1, first.step.setIndex)
        // The phone logs set 1 (an untagged Flutter id) and it syncs down into the same session.
        db.execute(
            "INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id, iteration, repetitions, weight, date) " +
                "VALUES (?, ?, 73, 7, 300, 2, 8, 60, ?)",
            listOf(uuid7(clock.now.toEpochMilli()), v.sessionId, clock.now.toString()),
        )
        val second = v.awaitState("set 2") { (it as? SessionState.Set)?.step?.setIndex == 2 } as SessionState.Set
        assertEquals(3, second.step.ofSets)
    }

    /** The app kicks an upload from `onQueued`: once per written set, never for a write the gate refused. */
    @Test
    fun aLoggedSetTellsTheHooks() = rig {
        val hooks = CountingHooks()
        val v = vm(hooks = hooks)
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        assertEquals("nothing written yet", emptyList<String>(), hooks.queued)
        v.logSet(0)
        assertEquals(1L, db.count("manager_workoutlog"))
        val sessionId = db.get("SELECT id FROM manager_workoutsession") { it.getString(0)!! }
        assertEquals(listOf(sessionId), hooks.queued)

        // A write the gate refuses: logSet passed its own check, then waits for the gate, and the account changes first.
        val refused = CountingHooks()
        val w = vm(hooks = refused)
        w.begin(strengthDay(), ExerciseKind.STRENGTH)
        w.awaitState("set") { it is SessionState.Set }
        val before = db.count("manager_workoutlog")
        val write = gate.switching { endSessions ->
            val job = scope.launch { w.logSet(0) }
            repeat(50) { kotlinx.coroutines.yield() } // the write is now waiting on the gate this block holds
            endSessions()
            job
        }
        write.join()
        assertEquals("no row", before, db.count("manager_workoutlog"))
        assertEquals("no call", emptyList<String>(), refused.queued)
    }

    // ---- account switch (binding item: no HR or log from account A after B signs in) ----------

    @Test
    fun accountSwitchEndsTheSessionAndDropsEveryLaterWrite() = rig {
        val hr = SessionHr(sink, gate, gate.epoch.value, syncLock)
        val v = vm(hr = hr)
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val t = clock.now
        hr.add(HrSample(t, 100))
        hr.add(HrSample(t.plusSeconds(6), 100))
        assertEquals(1L, db.count("hr_buffer"))

        // Account B signs in: Graph runs the clear inside AccountGate.switching (and under syncLock).
        gate.switching { endSessions ->
            endSessions()
            clearAccountData(db)
        }
        assertEquals(SessionState.Ended, v.awaitState("ended") { it == SessionState.Ended })

        // Everything account A's session still tries is dropped: sets, HR buckets, the flush, the
        // finish, a later set and the HR upload.
        v.logSet(v.shown())
        hr.add(HrSample(t.plusSeconds(12), 100))
        hr.add(HrSample(t.plusSeconds(18), 100))
        v.finish()
        v.logSet(v.shown())
        assertEquals(0L, db.count("manager_workoutsession"))
        assertEquals(0L, db.count("manager_workoutlog"))
        assertEquals(0L, db.count("hr_buffer"))
        assertEquals(0L, db.count("kv"))
        assertTrue("no HR upload under B's token", server.uploads.isEmpty())
        assertEquals(SessionState.Ended, v.state.value)
    }

    @Test
    fun sameAccountSignInKeepsTheSession() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        gate.switching { /* same subject: onAccountChange never runs, nothing ends */ }
        v.logSet(v.shown())
        assertEquals(1L, db.count("manager_workoutlog"))
        assertTrue(v.state.value is SessionState.Rest)
    }

    // ---- fix round 1 ---------------------------------------------------------------------------

    /** The (one) workout session's end; stop sessions are left out. */
    private suspend fun PowerSyncDatabase.sessionEnd(): String? =
        getOptional("SELECT datetime_end FROM manager_workoutsession WHERE coalesce(notes, '') NOT LIKE '[coach-watch stop=%'") { it.getStringOptional("datetime_end") ?: "" }

    /** The (one) workout session's notes; stop sessions are left out. */
    private suspend fun PowerSyncDatabase.sessionNotes(): String? =
        get("SELECT coalesce(notes, '') AS n FROM manager_workoutsession WHERE coalesce(notes, '') NOT LIKE '[coach-watch stop=%'") { it.getString("n") }
            .ifEmpty { null }

    /** I4: reopening a finished strength day is read-only: no hooks, no new end time, no HR. */
    @Test
    fun reopeningAFinishedStrengthDayIsReadOnly() = rig {
        val oneSet = strengthDay(entry(sets = 1))
        val v = vm()
        v.begin(oneSet, ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        v.skipRest()
        v.awaitState("all done") { it is SessionState.AllDone }
        v.finish()
        val end = db.sessionEnd()
        assertEquals(clock.now.toString(), end)

        clock.now = clock.now.plusSeconds(3 * 3600)
        val hooks = CountingHooks()
        val again = vm(hooks = hooks)
        again.begin(oneSet, ExerciseKind.STRENGTH)
        assertEquals(SessionState.DoneToday, again.state.value)
        assertEquals("no exercise, service or connection", 0, hooks.started)
        again.finish()
        assertEquals("datetime_end unchanged", end, db.sessionEnd())
        assertEquals(1L, db.count("manager_workoutlog"))
    }

    /** I4: a finished timed day never logs a second minutes block. */
    @Test
    fun reopeningAFinishedTimedDayIsReadOnly() = rig {
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 31 * 60_000L
        clock.now = clock.now.plusSeconds(31 * 60)
        v.finish()
        assertEquals(1L, db.count("manager_workoutlog"))
        val end = db.sessionEnd()

        clock.now = clock.now.plusSeconds(3600)
        val hooks = CountingHooks()
        val again = vm(hooks = hooks)
        again.begin(walkDay, ExerciseKind.WALK)
        assertEquals(SessionState.DoneToday, again.state.value)
        again.finish()
        assertEquals(0, hooks.started)
        assertEquals(1L, db.count("manager_workoutlog"))
        assertEquals(end, db.sessionEnd())
    }

    @Test
    fun timedUnderOneMinuteLogsNothing() = rig {
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 59_000
        v.finish()
        assertEquals(SessionState.Finished(), v.state.value)
        assertEquals(0L, db.count("manager_workoutlog"))
        assertTrue("the session still ends", db.sessionEnd()!!.isNotEmpty())
    }

    /** M4: joining an open timed session after a restart keeps its start. */
    @Test
    fun timedStartComesFromTheSessionStart() = rig {
        store.startOrJoin(walkDay, clock.now.minusSeconds(600)) // started 10 min ago, process died
        elapsedMs = 1_000_000
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        assertEquals(1_000_000L - 600_000L, (v.state.value as SessionState.Timed).startedAtElapsedMs)
    }

    /** M8: no auto-finish; "Add set" logs one more set of the last entry; Finish ends it. */
    @Test
    fun allSetsDoneAsksAndAddSetAddsOne() = rig {
        val v = vm()
        v.begin(strengthDay(entry(sets = 1)), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        v.skipRest()
        assertTrue(v.awaitState("all done") { it is SessionState.AllDone } is SessionState.AllDone)
        assertNull("still open", db.sessionEnd()?.takeIf { it.isNotEmpty() })
        v.addSet(v.shown())
        val extra = v.state.value as SessionState.Set
        assertEquals(2, extra.step.setIndex)
        assertEquals(2, extra.step.ofSets)
        v.logSet(v.shown())
        v.skipRest()
        assertTrue(v.awaitState("all done again") { it is SessionState.AllDone } is SessionState.AllDone)
        assertEquals(2L, db.count("manager_workoutlog"))
        v.finish()
        assertEquals(SessionState.Finished(), v.state.value)
    }

    @Test
    fun phoneLoggingTheLastSetShowsAllDone() = rig {
        val v = vm()
        v.begin(strengthDay(entry(sets = 1)), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        db.execute(
            "INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id, iteration, repetitions, weight, date) " +
                "VALUES (?, ?, 73, 7, 300, 2, 8, 60, ?)",
            listOf(uuid7(clock.now.toEpochMilli()), v.sessionId, clock.now.toString()),
        )
        assertTrue(v.awaitState("all done") { it is SessionState.AllDone } is SessionState.AllDone)
    }

    /** I5: strength, 30 min without interaction -> prompt (vibrates); 5 min without answer -> end at the last activity. */
    @Test
    fun idleStrengthSessionPromptsThenEndsAtTheLastActivity() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        val lastActivity = clock.now
        v.skipRest()
        val activityAt = clock.now
        elapsedMs += 29 * 60_000L
        clock.now = clock.now.plusSeconds(29 * 60)
        v.checkIdle()
        assertTrue(v.state.value is SessionState.Set)
        elapsedMs += 60_000L
        clock.now = clock.now.plusSeconds(60)
        v.checkIdle()
        assertTrue(v.state.value is SessionState.IdlePrompt)
        elapsedMs += 4 * 60_000L
        v.checkIdle()
        assertTrue("still asking", v.state.value is SessionState.IdlePrompt)
        elapsedMs += 60_000L
        clock.now = clock.now.plusSeconds(5 * 60)
        v.checkIdle()
        assertEquals(SessionState.Finished(NOTE_IDLE), v.state.value)
        assertEquals("end = the last activity, not now", activityAt.toString(), db.sessionEnd())
        assertTrue(!activityAt.isBefore(lastActivity))
    }

    @Test
    fun idlePromptContinueGoesBack() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        elapsedMs += 30 * 60_000L
        v.checkIdle()
        val p = v.state.value as SessionState.IdlePrompt
        v.continueSession()
        assertEquals(p.resume, v.state.value)
        elapsedMs += 6 * 60_000L
        v.checkIdle()
        assertTrue("activity reset by Continue", v.state.value is SessionState.Set)
    }

    /** I5 + R1: timed, 15 min past the planned 30 -> prompt; no answer -> ends at start + 30, 30 minutes. */
    @Test
    fun idleTimedSessionEndsAtThePlannedEnd() = rig {
        val start = clock.now
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 44 * 60_000L
        v.checkIdle()
        assertTrue(v.state.value is SessionState.Timed)
        elapsedMs += 60_000L
        clock.now = clock.now.plusSeconds(45 * 60)
        v.checkIdle()
        assertTrue(v.state.value is SessionState.IdlePrompt)
        elapsedMs += 5 * 60_000L
        clock.now = clock.now.plusSeconds(5 * 60)
        v.checkIdle()
        assertEquals(SessionState.Finished(NOTE_IDLE), v.state.value)
        assertEquals(30.0, db.logs().single()["reps"])
        assertEquals(start.plusSeconds(30 * 60).toString(), db.sessionEnd())
    }

    /** R1: Finish or the watch from the prompt never credit past the idle end. */
    @Test
    fun finishFromTheIdlePromptEndsAtTheIdleEnd() = rig {
        val start = clock.now
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 45 * 60_000L
        clock.now = clock.now.plusSeconds(45 * 60)
        v.checkIdle()
        elapsedMs += 3 * 60_000L
        clock.now = clock.now.plusSeconds(3 * 60)
        v.finish()
        assertEquals(30.0, db.logs().single()["reps"])
        assertEquals(start.plusSeconds(30 * 60).toString(), db.sessionEnd())
    }

    @Test
    fun strengthFinishFromThePromptEndsAtTheLastActivity() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.WEIGHT, 0)
        val activity = clock.now
        elapsedMs += 31 * 60_000L
        clock.now = clock.now.plusSeconds(31 * 60)
        v.checkIdle()
        assertTrue(v.state.value is SessionState.IdlePrompt)
        v.finish()
        assertEquals(activity.toString(), db.sessionEnd())
    }

    @Test
    fun theWatchEndingFromThePromptEndsAtTheIdleEnd() = rig {
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        val start = clock.now
        elapsedMs += 46 * 60_000L
        clock.now = clock.now.plusSeconds(46 * 60)
        v.checkIdle()
        v.endedByWatch()
        assertEquals(SessionState.Finished(NOTE_WATCH_ENDED), v.state.value)
        assertEquals(start.plusSeconds(30 * 60).toString(), db.sessionEnd())
    }

    /** R1: a timed session reopened hours later (process death) prompts at once and ends at start + planned. */
    @Test
    fun reopenAfterProcessDeathEndsAtThePlannedEnd() = rig {
        val start = clock.now.minusSeconds(3 * 3600)
        store.startOrJoin(walkDay, start)
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        assertTrue("prompt at once", v.state.value is SessionState.IdlePrompt)
        elapsedMs += 5 * 60_000L
        clock.now = clock.now.plusSeconds(5 * 60)
        v.checkIdle()
        assertEquals(30.0, db.logs().single()["reps"])
        assertEquals(start.plusSeconds(30 * 60).toString(), db.sessionEnd())
    }

    /** R2: after Continue the next prompt comes 15 min after the Continue, and ends there. */
    @Test
    fun continueOnATimedDayDoesNotRePromptAtOnce() = rig {
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 45 * 60_000L
        clock.now = clock.now.plusSeconds(45 * 60)
        v.checkIdle()
        v.continueSession()
        val continuedAt = clock.now
        elapsedMs += 30_000L
        v.checkIdle()
        assertTrue("no re-prompt 30 s later", v.state.value is SessionState.Timed)
        elapsedMs += 14 * 60_000L
        v.checkIdle()
        assertTrue(v.state.value is SessionState.Timed)
        elapsedMs += 31_000L
        clock.now = clock.now.plusSeconds(15 * 60 + 1)
        v.checkIdle()
        assertTrue(v.state.value is SessionState.IdlePrompt)
        v.finish()
        assertEquals("minutes up to the Continue", 45.0, db.logs().single()["reps"])
        assertEquals(continuedAt.toString(), db.sessionEnd())
    }

    /** R5: a second buzz one minute before the idle end; R3: the wake-up deadlines. */
    @Test
    fun idlePromptBuzzesAgainAndDeadlinesFollowTheState() = rig {
        val events = mutableListOf<SessionEvent>()
        val v = vm()
        val collector = scope.launch { v.events.collect { events += it } }
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        assertEquals(elapsedMs + IDLE_AFTER.toMillis(), v.nextDeadlineMs())
        v.logSet(v.shown())
        assertEquals("rest end first", elapsedMs + 120_000L, v.nextDeadlineMs())
        v.skipRest()
        elapsedMs += 30 * 60_000L
        v.checkIdle()
        val promptAt = elapsedMs
        assertEquals(promptAt + IDLE_FINAL_WARNING.toMillis(), v.nextDeadlineMs())
        elapsedMs += 4 * 60_000L
        v.tick()
        assertTrue(v.state.value is SessionState.IdlePrompt)
        assertEquals(promptAt + IDLE_ANSWER.toMillis(), v.nextDeadlineMs())
        awaitUntil(what = "events") { events.size >= 2 }
        assertEquals(listOf<SessionEvent>(SessionEvent.IdlePrompt, SessionEvent.IdleFinalWarning), events.takeLast(2))
        elapsedMs += 60_000L
        v.tick()
        assertTrue(v.state.value is SessionState.Finished)
        assertNull(v.nextDeadlineMs())
        collector.cancel()
    }

    /** R3: the alarm's tick ends a due rest even when the coroutine delay stalled. */
    @Test
    fun tickEndsADueRest() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        elapsedMs += 121_000L
        v.tick()
        assertEquals(2, (v.awaitState("set 2") { it is SessionState.Set } as SessionState.Set).step.setIndex)
    }

    /** I2: Health Services ended the exercise: the session is saved and closed. */
    @Test
    fun watchEndingTheExerciseClosesTheSession() = rig {
        val hooks = CountingHooks()
        val v = vm(hooks = hooks)
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.endedByWatch()
        assertEquals(SessionState.Finished(NOTE_WATCH_ENDED), v.state.value)
        assertEquals(1, hooks.finished)
        assertEquals(clock.now.toString(), db.sessionEnd())
    }

    /** M7: a finished or closed view model stops waiting on the account epoch. */
    @Test
    fun finishedOrClosedViewModelsStopWatchingTheAccount() = rig {
        val hooks = CountingHooks()
        val done = vm(hooks = hooks)
        done.begin(strengthDay(), ExerciseKind.STRENGTH)
        done.awaitState("set") { it is SessionState.Set }
        done.finish()
        val closed = vm(hooks = hooks)
        closed.close()
        gate.switching { end -> end() }
        kotlinx.coroutines.delay(100)
        assertEquals(SessionState.Finished(), done.state.value)
        assertEquals(SessionState.Idle, closed.state.value)
        assertEquals(0, hooks.ended)
    }

    // ---- fix wave W-1 / W-2: end markers ------------------------------------------------------

    /** W-2 (A-M8): only the automatic idle end (no answer) tags `ended=idle`; a Finish from the prompt does not. */
    @Test
    fun theIdleTimeoutTagsEndedIdle() = rig {
        val v = vm()
        v.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 45 * 60_000L
        clock.now = clock.now.plusSeconds(45 * 60)
        v.checkIdle()
        elapsedMs += 5 * 60_000L
        v.checkIdle()
        assertEquals(SessionState.Finished(NOTE_IDLE), v.state.value)
        assertEquals(ENDED_IDLE, db.sessionNotes())

        clearAccountData(db)
        val f = vm()
        f.begin(walkDay, ExerciseKind.WALK)
        elapsedMs += 45 * 60_000L
        clock.now = clock.now.plusSeconds(45 * 60)
        f.checkIdle()
        f.finish()
        assertEquals("the user confirmed: no marker", null, db.sessionNotes())
    }

    /** A plain Finish and the watch's own end write no marker. */
    @Test
    fun aNormalFinishWritesNoMarker() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.finish()
        assertEquals(null, db.sessionNotes())
    }

    // ---- the workout on exercise pages (session screens, Task 6) -------------------------------

    @Test
    fun aPhoneLogCarriesItsValuesToTheWatch() = rig {   // targets are 8 x 60, RIR 2: the phone logs other values
        val v = vm(); v.begin(threeDay(), ExerciseKind.STRENGTH); v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.WEIGHT, 3)
        phoneLog(v, 300, 73, reps = 6.0, weight = 70.0, rir = 1.0)
        v.awaitState("set 2") { (it as? SessionState.Set)?.step?.setIndex == 2 }
        val s = v.state.value as SessionState.Set
        assertEquals(70.0, s.weight); assertEquals(6.0, s.reps); assertEquals(1.0, s.rir)
    }

    @Test
    fun aPhoneLogWithoutRirTakesTheTargetRir() = rig {
        val v = vm(); v.begin(threeDay(), ExerciseKind.STRENGTH); v.awaitState("set") { it is SessionState.Set }
        phoneLog(v, 300, 73, reps = 6.0, weight = 70.0)               // rir null, unit 1 (the plan's)
        v.awaitState("set 2") { (it as? SessionState.Set)?.step?.setIndex == 2 }
        val s = v.state.value as SessionState.Set
        assertEquals(70.0, s.weight); assertEquals(6.0, s.reps); assertEquals("rir from the target", 2.0, s.rir)
    }

    private fun threeDay() = strengthDay(entry(300, 73), entry(301, 74, sets = 2), entry(302, 75))

    /**
     * A log the phone wrote into [v]'s session (an untagged id), a minute after the previous one: logs
     * with equal times sort by their random ids, so "most recent" would be random.
     */
    private suspend fun Rig.phoneLog(
        v: SessionViewModel, slot: Long, exercise: Long,
        reps: Double = 8.0, weight: Double = 60.0, rir: Double? = null, unit: Int? = 1, repsUnit: Int? = 1,
    ): String {
        clock.now = clock.now.plusSeconds(60)
        val id = uuid7(clock.now.toEpochMilli())
        db.execute(
            "INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id, iteration, repetitions, weight, rir, " +
                "weight_unit_id, repetitions_unit_id, date) VALUES (?, ?, ?, 7, ?, 2, ?, ?, ?, ?, ?, ?)",
            listOf(id, v.sessionId, exercise, slot, reps, weight, rir, unit, repsUnit, clock.now.toString()),
        )
        return id
    }

    private suspend fun Rig.deleteLog(id: String) = db.execute("DELETE FROM manager_workoutlog WHERE id = ?", listOf(id))

    /**
     * A session whose logs [phone] writes through a first view model, joined by a second view model that
     * `begin`s the same day afterwards (process death and restart): its start decides the page.
     */
    private suspend fun Rig.rejoin(day: DayPlan, phone: suspend (SessionViewModel) -> Unit): SessionViewModel {
        val first = vm(hr = null)
        first.begin(day, ExerciseKind.STRENGTH)
        first.awaitState("first set") { it is SessionState.Set }
        phone(first)
        first.close()
        val second = vm()
        second.begin(day, ExerciseKind.STRENGTH)
        assertEquals("joined the same session", first.sessionId, second.sessionId)
        return second
    }

    /** 300 x3, 302 x3, 301 x2: every entry done, 301 last. */
    private suspend fun Rig.completeWith301Last(v: SessionViewModel): List<String> =
        List(3) { phoneLog(v, 300, 73) } + List(3) { phoneLog(v, 302, 75) } + List(2) { phoneLog(v, 301, 74) }

    private fun SessionState.isSetOn(slot: Long, setIndex: Int? = null): Boolean =
        this is SessionState.Set && step.entry.slotEntryId == slot && (setIndex == null || step.setIndex == setIndex)

    private fun SessionState.wk(): Workout = (this as SessionState.Strength).workout

    private suspend fun SessionViewModel.logAndSkip() {
        logSet(shown())
        skipRest()
    }

    /** The page the wearer sees: the current exercise (the screens pass the index of the page tapped). */
    private fun SessionViewModel.shown(): Int = when (val s = state.value) {
        is SessionState.Strength -> s.workout.current
        is SessionState.IdlePrompt -> (s.resume as? SessionState.Strength)?.workout?.current ?: 0
        else -> 0
    }

    private fun Rig.collectEvents(v: SessionViewModel): MutableList<SessionEvent> {
        val events = java.util.Collections.synchronizedList(mutableListOf<SessionEvent>())
        scope.launch { v.events.collect { events += it } }
        return events
    }

    @Test
    fun statesFollowTheWorkout() {
        val bench = entry(300, 73)
        val row = entry(301, 74, sets = 2)
        fun page(e: SlotEntryPlan, logged: Int) = ExercisePage(e, logged, e.sets, e.target.reps, e.target.weight, e.target.rir)
        val open = Workout(listOf(page(bench, 1), page(row, 0)), current = 0)

        val set = open.toState()
        assertTrue("open page: Set, $set", set is SessionState.Set)
        set as SessionState.Set
        assertEquals(Step(bench, 2, 3), set.step)
        assertEquals(8.0, set.reps)
        assertEquals(60.0, set.weight)
        assertEquals(2.0, set.rir)
        assertEquals(open, set.workout)

        val rest = open.resting(RestTimer(5_000, 120, defaulted = false)).toState()
        assertTrue("resting: Rest, $rest", rest is SessionState.Rest)
        rest as SessionState.Rest
        assertEquals(5_000L, rest.endsAtElapsedMs)
        assertEquals(120, rest.seconds)
        assertEquals(false, rest.defaulted)

        val done = Workout(listOf(page(bench, 3), page(row, 0)), current = 0).toState()
        assertTrue("done page, no rest: ExerciseDone, $done", done is SessionState.ExerciseDone)

        val all = Workout(listOf(page(bench, 3), page(row, 2)), current = 1, onAllDone = true).toState()
        assertTrue("on the All-done page: AllDone, $all", all is SessionState.AllDone)
        assertEquals(1, all.workout.current)
    }

    @Test
    fun beginRejoinsTheMostRecentlyLoggedExercise() = rig {
        val v = rejoin(threeDay()) { first ->
            phoneLog(first, 300, 73)
            phoneLog(first, 301, 74)
        }
        val s = v.state.value
        assertTrue("$s", s.isSetOn(301, setIndex = 2))
    }

    @Test
    fun beginGoesForwardFromADoneExercise() = rig {
        val v = rejoin(threeDay()) { first ->
            phoneLog(first, 300, 73)
            phoneLog(first, 301, 74)
            phoneLog(first, 301, 74)
        }
        val s = v.state.value
        assertTrue("$s", s.isSetOn(302, setIndex = 1))
    }

    @Test
    fun beginWithEveryEntryDoneShowsAllDone() = rig {
        val v = rejoin(threeDay()) { completeWith301Last(it) }
        val s = v.state.value
        assertTrue("$s", s is SessionState.AllDone)
        assertEquals(1, s.wk().current)
    }

    @Test
    fun swipingAwayAfterOneSetAndBack() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logAndSkip()
        v.selectPage(1)
        assertTrue("${v.state.value}", v.state.value.isSetOn(301, setIndex = 1))
        v.selectPage(0)
        assertTrue("${v.state.value}", v.state.value.isSetOn(300, setIndex = 2))
    }

    @Test
    fun adjustedValuesAreLoggedAndCarriedToTheNextSet() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.WEIGHT, 1)
        v.logAndSkip()
        assertEquals(62.5, db.logs().single()["weight"] as Double, 1e-9)
        val next = v.state.value as SessionState.Set
        assertEquals(2, next.step.setIndex)
        assertEquals(62.5, next.weight)
    }

    @Test
    fun aRestEndFollowsThePageSwipedTo() = rig {
        val v = vm()
        val events = collectEvents(v)
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        v.selectPage(1)
        assertTrue("still resting on page 1", v.state.value is SessionState.Rest && v.state.value.wk().current == 1)
        elapsedMs += 121_000L
        v.tick()
        assertTrue("${v.state.value}", v.state.value.isSetOn(301, setIndex = 1))
        awaitUntil(what = "rest over") { SessionEvent.RestOver in events }
    }

    @Test
    fun skippingARestOnADonePageGoesForward() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logAndSkip()
        v.logAndSkip()
        v.logSet(v.shown())
        val rest = v.state.value
        assertTrue("$rest", rest is SessionState.Rest)
        assertEquals(0, rest.wk().current)
        v.skipRest()
        assertTrue("${v.state.value}", v.state.value.isSetOn(301, setIndex = 1))
    }

    @Test
    fun aPhoneLogDuringARestUpdatesTheRest() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        phoneLog(v, 300, 73)
        phoneLog(v, 300, 73)
        val s = v.awaitState("300 done") { it is SessionState.Strength && !it.workout.pages[0].open }
        assertTrue("still resting: $s", s is SessionState.Rest)
        assertEquals(1, s.wk().nextFrom(0))
        v.skipRest()
        assertTrue("${v.state.value}", v.state.value.isSetOn(301, setIndex = 1))
    }

    @Test
    fun theDayCompletedDuringARestShowsAllDoneAtItsEnd() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        repeat(2) { phoneLog(v, 300, 73) }
        repeat(2) { phoneLog(v, 301, 74) }
        repeat(3) { phoneLog(v, 302, 75) }
        val s = v.awaitState("day complete") { it is SessionState.Strength && it.workout.allDone }
        assertTrue("still resting: $s", s is SessionState.Rest)
        assertEquals(false, s.wk().hasAllDonePage)
        v.skipRest()
        val after = v.state.value
        assertTrue("$after", after is SessionState.AllDone)
        assertEquals(0, after.wk().current)
    }

    @Test
    fun theDayCompletedFromThePhoneShowsAllDone() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        repeat(3) { v.logAndSkip() }
        assertTrue("${v.state.value}", v.state.value.isSetOn(301))
        v.selectPage(0)
        assertTrue("${v.state.value}", v.state.value is SessionState.ExerciseDone)
        repeat(2) { phoneLog(v, 301, 74) }
        repeat(3) { phoneLog(v, 302, 75) }
        val s = v.awaitState("all done") { it is SessionState.AllDone }
        assertEquals(0, s.wk().current)
    }

    @Test
    fun aPhoneLogForAnotherExerciseKeepsThePage() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        phoneLog(v, 301, 74)
        val s = v.awaitState("301 counted") { it is SessionState.Strength && it.workout.pages[1].logged == 1 }
        assertTrue("$s", s.isSetOn(300, setIndex = 1))
    }

    @Test
    fun aDeletedLogReopensADoneDay() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val ids = completeWith301Last(v)
        v.awaitState("all done") { it is SessionState.AllDone }
        deleteLog(ids.last())
        val s = v.awaitState("reopened") { it !is SessionState.AllDone }
        assertTrue("$s", s.isSetOn(301, setIndex = 2))
    }

    @Test
    fun continueAfterLogsChangedDuringThePrompt() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        elapsedMs += 30 * 60_000L
        v.checkIdle()
        assertTrue(v.state.value is SessionState.IdlePrompt)
        repeat(3) { phoneLog(v, 300, 73) }
        kotlinx.coroutines.delay(200) // the log watcher sees them during the prompt (and leaves it alone)
        assertTrue(v.state.value is SessionState.IdlePrompt)
        v.continueSession()
        assertTrue("${v.state.value}", v.state.value.isSetOn(301, setIndex = 1))
    }

    @Test
    fun continueAfterTheRestRanOutEndsTheRest() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        elapsedMs += 30 * 60_000L
        v.checkIdle()
        val p = v.state.value
        assertTrue("$p", p is SessionState.IdlePrompt && p.resume is SessionState.Rest)
        v.continueSession()
        assertTrue("${v.state.value}", v.state.value.isSetOn(300, setIndex = 2))
    }

    @Test
    fun addSetOnAllDoneReopensTheCurrentExercise() = rig {
        val v = rejoin(threeDay()) { completeWith301Last(it) }
        assertTrue(v.state.value is SessionState.AllDone)
        assertEquals(1, v.state.value.wk().current)
        v.addSet(v.shown())
        val s = v.state.value
        assertTrue("$s", s.isSetOn(301, setIndex = 3))
        assertEquals(3, (s as SessionState.Set).step.ofSets)
    }

    @Test
    fun addSetOnAnOpenExerciseOnlyRaisesTheTotal() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.REPS, 1)
        v.addSet(v.shown())
        val s = v.state.value as SessionState.Set
        assertEquals(1, s.step.setIndex)
        assertEquals(4, s.step.ofSets)
        assertEquals(9.0, s.reps)
    }

    @Test
    fun aSecondSkipDoesNothing() = rig {
        val v = vm()
        val events = collectEvents(v)
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        repeat(3) { v.logAndSkip() }
        assertTrue("${v.state.value}", v.state.value.isSetOn(301, setIndex = 1))
        v.selectPage(0)
        val done = v.state.value
        assertTrue("$done", done is SessionState.ExerciseDone)
        v.skipRest()
        assertEquals(done, v.state.value)
        kotlinx.coroutines.delay(100)
        assertTrue("no rest-over buzz: $events", SessionEvent.RestOver !in events)
    }

    @Test
    fun reopeningACompleteDayShowsAllDone() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        completeWith301Last(v)
        v.awaitState("all done") { it is SessionState.AllDone }
        v.selectPage(0)
        assertTrue("${v.state.value}", v.state.value is SessionState.ExerciseDone)
        v.reopened()
        assertTrue("${v.state.value}", v.state.value is SessionState.AllDone)
        v.close()

        clearAccountData(db)
        val open = vm()
        open.begin(threeDay(), ExerciseKind.STRENGTH)
        val before = open.awaitState("set") { it is SessionState.Set }
        open.reopened()
        assertEquals("an open day: nothing changes", before, open.state.value)
    }

    @Test
    fun aSecondLogDuringTheWriteWritesNothing() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val a = scope.launch { v.logSet(v.shown()) }
        val b = scope.launch { v.logSet(v.shown()) }
        a.join()
        b.join()
        assertEquals(1L, db.count("manager_workoutlog"))
        assertTrue("${v.state.value}", v.state.value is SessionState.Rest)
    }

    @Test
    fun swipingCountsAsActivity() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        elapsedMs += 29 * 60_000L
        v.selectPage(1)
        elapsedMs += 2 * 60_000L
        v.checkIdle()
        assertTrue("no prompt: ${v.state.value}", v.state.value.isSetOn(301))
    }

    @Test
    fun anExerciseDonePageIdlesLikeTheOthers() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        repeat(3) { v.logAndSkip() }
        elapsedMs += 60_000L
        v.selectPage(0)
        assertTrue("${v.state.value}", v.state.value is SessionState.ExerciseDone)
        assertEquals(elapsedMs + IDLE_AFTER.toMillis(), v.nextDeadlineMs())
        elapsedMs += IDLE_AFTER.toMillis()
        v.checkIdle()
        assertTrue("${v.state.value}", v.state.value is SessionState.IdlePrompt)
    }

    /** Log from a page other than the current exercise (a stale tap): the page becomes current, nothing is written. */
    @Test
    fun logFromAnotherPageOnlySelectsIt() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val before = v.state.value.wk()
        v.logSet(1)
        assertEquals(0L, db.count("manager_workoutlog"))
        val s = v.state.value
        assertTrue("no rest, set face of 301: $s", s.isSetOn(301, setIndex = 1))
        assertEquals(before.pages, s.wk().pages)
        assertEquals(1, s.wk().current)
        v.logSet(1)
        assertEquals("the next tap logs", 1L, db.count("manager_workoutlog"))
        assertEquals(301L, db.logs().single()["slot"])
    }

    @Test
    fun adjustFromAnotherPageOnlySelectsIt() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val before = v.state.value.wk()
        v.adjust(1, Field.WEIGHT, 1)
        val s = v.state.value
        assertEquals(1, s.wk().current)
        assertEquals("no value changed", before.pages, s.wk().pages)
        v.adjust(1, Field.WEIGHT, 1)
        assertEquals(62.5, (v.state.value as SessionState.Set).weight)
    }

    @Test
    fun addSetFromAnotherPageOnlySelectsIt() = rig {
        val v = vm()
        v.begin(threeDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val before = v.state.value.wk()
        v.addSet(2)
        val s = v.state.value
        assertEquals(2, s.wk().current)
        assertEquals("no set added", before.pages, s.wk().pages)
        v.addSet(2)
        assertEquals(4, (v.state.value as SessionState.Set).step.ofSets)
    }

    /** §8.5: the row a logged set writes, every column, is what 0.1.2 wrote; Finish writes the end only. */
    @Test
    fun theLoggedRowIsWhatVersion012Wrote() = rig {
        val v = vm()
        v.begin(strengthDay(entry(300, 73, target = target(reps = 8.0, unit = 1, weight = 60.0, rir = 2.0))), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.WEIGHT, 1)
        v.adjust(v.shown(), Field.RIR, -1)
        clock.now = clock.now.plusSeconds(30)
        val loggedAt = clock.now
        v.logSet(v.shown())
        val row = db.get(
            "SELECT exercise_id, routine_id, slot_entry_id, iteration, repetitions, repetitions_unit_id, repetitions_target, " +
                "weight, weight_unit_id, weight_target, rir, rir_target, date, session_id FROM manager_workoutlog",
        ) { c ->
            mapOf(
                "exercise_id" to c.getLongOptional("exercise_id"), "routine_id" to c.getLongOptional("routine_id"),
                "slot_entry_id" to c.getLongOptional("slot_entry_id"), "iteration" to c.getLongOptional("iteration"),
                "repetitions" to c.getDoubleOptional("repetitions"), "repetitions_unit_id" to c.getLongOptional("repetitions_unit_id"),
                "repetitions_target" to c.getDoubleOptional("repetitions_target"), "weight" to c.getDoubleOptional("weight"),
                "weight_unit_id" to c.getLongOptional("weight_unit_id"), "weight_target" to c.getDoubleOptional("weight_target"),
                "rir" to c.getDoubleOptional("rir"), "rir_target" to c.getDoubleOptional("rir_target"),
                "date" to c.getStringOptional("date"), "session_id" to c.getStringOptional("session_id"),
            )
        }
        assertEquals(
            mapOf(
                "exercise_id" to 73L, "routine_id" to 7L, "slot_entry_id" to 300L, "iteration" to 2L,
                "repetitions" to 8.0, "repetitions_unit_id" to 1L, "repetitions_target" to 8.0,
                "weight" to 62.5, "weight_unit_id" to 1L, "weight_target" to 60.0,
                "rir" to 1.0, "rir_target" to 2.0,
                "date" to loggedAt.toString(), "session_id" to v.sessionId,
            ),
            row,
        )
        assertEquals(1L, db.count("manager_workoutlog"))
        val notes = suspend {
            db.get("SELECT notes FROM manager_workoutsession WHERE id = ?", listOf(v.sessionId)) { listOf(it.getStringOptional("notes")) } // null kept apart from ""
        }
        val notesBefore = notes()
        clock.now = clock.now.plusSeconds(45)
        v.finish()
        assertEquals(clock.now.toString(), db.sessionEnd())
        assertEquals(notesBefore, notes())
        assertEquals(1L, db.count("manager_workoutlog"))
    }

    // ---- Task 6: the hold is told once the Finish-time heart-rate upload returned ----------------

    /** Records the hooks and the heart-rate finish in the order they run. */
    private class OrderHooks(val order: MutableList<String>) : SessionHooks {
        var told = 0
        override suspend fun onFinished(sessionId: String) { order += "onFinished" }
        override fun afterHeartRateRecorded(sessionId: String) {
            told++
            order += "afterHeartRateRecorded"
        }
    }

    @Test
    fun heartRateIsRecordedBeforeTheHoldIsToldToCheck() = rig {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val hr = object : SessionHr(sink, gate, gate.epoch.value, syncLock) {
            override suspend fun finish(maxRows: Int, limitMs: Long): Int {
                order += "hr.finish"
                return super.finish(maxRows, limitMs)
            }
        }
        val v = vm(hr = hr, hooks = OrderHooks(order))
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.finish()
        assertEquals(listOf("onFinished", "hr.finish", "afterHeartRateRecorded"), order.toList())
    }

    @Test
    fun theHoldIsToldEvenWhenTheHeartRateRecordFails() = rig {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val hr = object : SessionHr(sink, gate, gate.epoch.value, syncLock) {
            override suspend fun finish(maxRows: Int, limitMs: Long): Int = throw IllegalStateException("record failed")
        }
        val hooks = OrderHooks(order)
        val v = vm(hr = hr, hooks = hooks)
        v.begin(strengthDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        val thrown = runCatching { v.finish() }.exceptionOrNull()
        assertTrue("$thrown", thrown is IllegalStateException)
        assertEquals(1, hooks.told)
    }

    // ---- editing a logged set (0.2.2 Task 3) -----------------------------------------------------

    /** A pound day: the class's other days are in kg (unit 1), which edit too, in steps of 2.5. */
    private fun lbDay() = strengthDay(entry(target = target(weight = 135.0, unit = 2)))

    private suspend fun PowerSyncDatabase.crudFor(id: String) =
        get("SELECT count(*) FROM ps_crud WHERE json_extract(data, '$.id') = ?", listOf(id)) { it.getLong(0)!! }

    private suspend fun PowerSyncDatabase.row(id: String) = logs().single { it["id"] == id }

    private fun SessionState.draft(): SetEdit = (this as SessionState.EditSet).edit

    /** Starts [lbDay], logs set 1 (the rest runs) and returns the view model and the logged row's id. */
    private suspend fun Rig.loggedLb(hooks: SessionHooks = SessionHooks.NONE): Pair<SessionViewModel, String> {
        val v = vm(hooks = hooks)
        v.begin(lbDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        return v to (db.logs().single()["id"] as String)
    }

    /**
     * Holds a PowerSync write transaction open until the returned gate completes, so any other write
     * (`updateLog`) waits for it. Returns once the transaction is open.
     */
    private suspend fun Rig.holdWrites(): Pair<CompletableDeferred<Unit>, Job> {
        val release = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        val holder = scope.launch {
            db.writeTransactionAsync { _ ->
                open.complete(Unit)
                release.await()
            }
        }
        open.await()
        return release to holder
    }

    @Test
    fun theDraftIsTheRowsValuesNotThePages() = rig {
        val v = vm()
        v.begin(lbDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.adjust(v.shown(), Field.REPS, -1)       // 7
        v.adjust(v.shown(), Field.WEIGHT, 3)      // 150 lb
        v.adjust(v.shown(), Field.RIR, 2)         // 4
        v.logAndSkip()
        val id = db.logs().single()["id"] as String
        v.adjust(v.shown(), Field.REPS, 5)        // 12
        v.adjust(v.shown(), Field.WEIGHT, -4)     // 130 lb
        val set = v.state.value as SessionState.Set
        assertEquals(2, set.step.setIndex)
        assertEquals(12.0, set.reps)
        assertEquals(130.0, set.weight)
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        val e = v.state.value.draft()
        assertEquals(7.0, e.reps)
        assertEquals(150.0, e.weight)
        assertEquals(4.0, e.rir)
    }

    @Test
    fun aKgEditSavesAndCarries() = rig {
        val v = vm()
        v.begin(strengthDay(), ExerciseKind.STRENGTH)   // a kg day: 60 kg
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        val id = db.logs().single()["id"] as String
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)                    // 62.5 kg
        v.saveEdit()
        assertEquals(1L, db.count("manager_workoutlog"))
        assertEquals(62.5, db.row(id)["weight"])
        assertEquals(1L, db.row(id)["weight_unit"])
        assertFalse("${v.state.value}", v.state.value is SessionState.EditSet)
        val w = v.state.value.wk()
        assertEquals("the open set carries the saved weight", 62.5, w.pages[w.current].weight)
    }

    @Test
    fun anAdjustDuringASaveIsIgnored() = rig {
        val (v, id) = loggedLb()
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)                            // 140 lb: the pre-save draft
        val (release, holder) = holdWrites()
        val save = scope.launch { v.saveEdit() }
        v.awaitState("saving") { (it as? SessionState.EditSet)?.edit?.saving == true }
        v.adjustEdit(Field.REPS, 1)
        assertEquals("the draft is unchanged", 8.0, v.state.value.draft().reps)
        assertEquals(140.0, v.state.value.draft().weight)
        release.complete(Unit)
        withTimeout(10_000) { save.join(); holder.join() }
        val row = db.row(id)
        assertEquals(8.0, row["reps"])
        assertEquals(140.0, row["weight"])
        assertFalse("${v.state.value}", v.state.value is SessionState.EditSet)
    }

    @Test
    fun cancelIsIgnoredWhileSaving() = rig {
        val (v, id) = loggedLb()
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        val (release, holder) = holdWrites()
        val save = scope.launch { v.saveEdit() }
        v.awaitState("saving") { (it as? SessionState.EditSet)?.edit?.saving == true }
        v.cancelEdit()
        assertTrue("still editing: ${v.state.value}", v.state.value is SessionState.EditSet)
        assertTrue("still saving", v.state.value.draft().saving)
        release.complete(Unit)
        withTimeout(10_000) { save.join(); holder.join() }
        assertFalse("the save closed the edit: ${v.state.value}", v.state.value is SessionState.EditSet)
        assertEquals(140.0, db.row(id)["weight"])
    }

    @Test
    fun aCancelledSaveDoesNotStayStuck() = rig {
        val (v, id) = loggedLb()
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        val (release, holder) = holdWrites()
        val save = scope.launch { v.saveEdit() }
        v.awaitState("saving") { (it as? SessionState.EditSet)?.edit?.saving == true }
        save.cancel()
        withTimeout(10_000) { save.join() }
        assertFalse("not stuck saving: ${v.state.value}", v.state.value is SessionState.EditSet)
        release.complete(Unit)
        withTimeout(10_000) { holder.join() }
        assertEquals("never a new row", 1L, db.count("manager_workoutlog"))
        val weight = db.row(id)["weight"]
        assertTrue("unchanged or the draft: $weight", weight == 135.0 || weight == 140.0)
    }

    @Test
    fun aFailedSaveClosesTheEdit() = rig {
        val (v, id) = loggedLb()
        val triggers = db.getAll(
            "SELECT tbl_name, sql FROM sqlite_master WHERE type = 'trigger' AND name LIKE '%manager_workoutlog%'",
        ) { it.getString("tbl_name") }
        assertTrue("the view's update writes ps_data__manager_workoutlog: $triggers", "manager_workoutlog" in triggers)
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        db.execute("CREATE TEMP TRIGGER fail_edit BEFORE UPDATE ON ps_data__manager_workoutlog BEGIN SELECT RAISE(ABORT, 'test'); END")
        val base = db.crudFor(id)
        val records = Collections.synchronizedList(mutableListOf<String>())
        val handler = object : java.util.logging.Handler() {
            override fun publish(r: java.util.logging.LogRecord) {
                if (r.loggerName == SessionViewModel::class.java.name) records += "${r.message} ${r.parameters?.joinToString()} ${r.thrown}"
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val root = java.util.logging.Logger.getLogger("")
        root.addHandler(handler)
        try {
            v.saveEdit()
        } finally {
            root.removeHandler(handler)
        }
        assertFalse("not stuck saving: ${v.state.value}", v.state.value is SessionState.EditSet)
        assertEquals("unchanged", 135.0, db.row(id)["weight"])
        assertEquals("no CRUD entry", base, db.crudFor(id))
        assertEquals("one line: $records", 1, records.size)
        assertTrue("names an exception class: $records", records.single().contains("Exception"))
        assertFalse("no message text: $records", records.single().contains("test"))
    }

    @Test
    fun aSaveAfterAnAccountChangeWritesNothing() = rig {
        val hooks = CountingHooks()
        val (v, id) = loggedLb(hooks)
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        val base = db.crudFor(id)
        val queued = hooks.queued.size
        gate.switching { endSessions -> endSessions() }
        v.saveEdit()
        v.awaitState("ended") { it == SessionState.Ended }
        assertEquals("no UPDATE", 135.0, db.row(id)["weight"])
        assertEquals("no CRUD entry", base, db.crudFor(id))
        assertEquals("no onQueued", queued, hooks.queued.size)
    }

    @Test
    fun aSaveIsOneUpdateNeverANewRow() = rig {
        val (v, id) = loggedLb()
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        v.saveEdit()
        assertEquals(1L, db.count("manager_workoutlog"))
        assertEquals(140.0, db.row(id)["weight"])
        val last = db.get("SELECT json_extract(data, '$.op') AS op, json_extract(data, '$.id') AS row_id FROM ps_crud ORDER BY id DESC LIMIT 1") {
            it.getString("op") to it.getString("row_id")
        }
        assertEquals("PATCH" to id, last)
        val s = v.state.value
        assertTrue("left the edit: $s", s is SessionState.Set || s is SessionState.Rest)
    }

    @Test
    fun anUnchangedSaveWritesNothing() = rig {
        val hooks = CountingHooks()
        val (v, id) = loggedLb(hooks)
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        val base = db.crudFor(id)
        val queued = hooks.queued.size
        v.saveEdit()
        assertEquals("no CRUD entry", base, db.crudFor(id))
        assertEquals("no onQueued", queued, hooks.queued.size)
        assertFalse("left the edit: ${v.state.value}", v.state.value is SessionState.EditSet)
    }

    @Test
    fun aSaveAsksForAnUpload() = rig {
        val hooks = CountingHooks()
        val (v, id) = loggedLb(hooks)
        val base = hooks.queued.size
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        v.saveEdit()
        assertEquals("once after a written save", listOf(v.sessionId), hooks.queued.drop(base))

        // A draft with no net change: no write, no call.
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        v.adjustEdit(Field.WEIGHT, -1)
        v.saveEdit()
        assertEquals(1, hooks.queued.size - base)

        // The row already holds the draft's values (the phone made the same fix): updateLog says UNCHANGED.
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)                                  // 145 lb
        db.execute("UPDATE manager_workoutlog SET weight = 145 WHERE id = ?", listOf(id))
        awaitUntil(what = "the phone's fix") { db.row(id)["weight"] == 145.0 }
        assertTrue("the edit stays open: ${v.state.value}", v.state.value is SessionState.EditSet)
        v.saveEdit()
        assertEquals(1, hooks.queued.size - base)
        assertFalse("${v.state.value}", v.state.value is SessionState.EditSet)
    }

    @Test
    fun theRestRunsOutWhileEditing() = rig {
        val v = vm()
        val events = collectEvents(v)
        v.begin(lbDay(), ExerciseKind.STRENGTH)
        v.awaitState("set") { it is SessionState.Set }
        v.logSet(v.shown())
        val id = db.logs().single()["id"] as String
        assertTrue(v.state.value is SessionState.Rest)
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        elapsedMs += 121_000L
        v.tick()
        awaitUntil(what = "rest over") { SessionEvent.RestOver in events }
        val s = v.state.value
        assertTrue("still editing: $s", s is SessionState.EditSet)
        assertNull(s.wk().rest)
        v.cancelEdit()
        val set = v.state.value
        assertTrue("$set", set is SessionState.Set)
        assertEquals(2, (set as SessionState.Set).step.setIndex)
    }

    @Test
    fun theNextDeadlineCountsTheRestWhileEditing() = rig {
        val (v, id) = loggedLb()
        val end = (v.state.value as SessionState.Rest).endsAtElapsedMs
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        assertEquals(end, v.nextDeadlineMs())
    }

    @Test
    fun editingCountsAsActivity() = rig {
        val (v, id) = loggedLb()
        v.skipRest()
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        elapsedMs += 29 * 60_000L
        clock.now = clock.now.plusSeconds(29 * 60)
        v.adjustEdit(Field.REPS, 1)
        elapsedMs += 2 * 60_000L
        clock.now = clock.now.plusSeconds(2 * 60)
        v.checkIdle()
        assertFalse("${v.state.value}", v.state.value is SessionState.IdlePrompt)
    }

    @Test
    fun aDeletedRowClosesTheEditWithoutAWrite() = rig {
        val hooks = CountingHooks()
        val (v, id) = loggedLb(hooks)
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        deleteLog(id)
        v.awaitState("edit closed") { it !is SessionState.EditSet }
        val base = db.crudFor(id)
        val queued = hooks.queued.size
        v.saveEdit()
        assertEquals("no CRUD entry", base, db.crudFor(id))
        assertEquals("no onQueued", queued, hooks.queued.size)
    }

    @Test
    fun anIdleEndWhileEditingFinishesWithoutTheEdit() = rig {
        val (v, id) = loggedLb()
        v.skipRest()
        v.openEdit(0, id)
        assertTrue("${v.state.value}", v.state.value is SessionState.EditSet)
        v.adjustEdit(Field.WEIGHT, 1)
        val base = db.crudFor(id)
        elapsedMs += 30 * 60_000L
        clock.now = clock.now.plusSeconds(30 * 60)
        v.checkIdle()
        assertTrue("${v.state.value}", v.state.value is SessionState.IdlePrompt)
        elapsedMs += 5 * 60_000L
        clock.now = clock.now.plusSeconds(5 * 60)
        v.checkIdle()
        assertEquals(SessionState.Finished(NOTE_IDLE), v.state.value)
        assertEquals("unchanged", 135.0, db.row(id)["weight"])
        assertEquals("no CRUD entry for the row", base, db.crudFor(id))
    }
}
