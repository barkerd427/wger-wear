package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.getDoubleOptional
import com.powersync.db.getLong
import com.powersync.db.getLongOptional
import com.powersync.db.getStringOptional
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.entry
import io.github.barkerd427.wgerwear.core.uuid.isWatchTagged
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.github.barkerd427.wgerwear.core.uuid.uuid7Tagged
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GymStoreTest {
    private val zone = ZoneId.of("America/New_York")
    private val day = DayPlan(
        routineId = 7, dayId = 21, iteration = 2, date = LocalDate.parse("2026-11-01"), label = "Push",
        isRest = false, description = "", entries = listOf(entry(id = 300, exerciseId = 73, weight = 60.0)),
    )

    private fun at(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    private fun withStore(test: suspend CoroutineScope.(PowerSyncDatabase, GymStore) -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        try {
            test(db, GymStore(db, Clock.system(zone), zone))
        } finally {
            db.close()
        }
    }

    /** A session as the Flutter app writes it (millisecond UTC ISO strings, no tag). */
    private suspend fun PowerSyncDatabase.flutterSession(
        start: Instant, end: Instant? = null, routineId: Long? = 7, notes: String = "",
    ): String {
        val id = uuid7(start.toEpochMilli())
        execute(
            "INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, notes, datetime_start, datetime_end, date) " +
                "VALUES (?, ?, 21, '2', ?, ?, ?, ?)",
            listOf(id, routineId, notes, iso(start), end?.let(::iso), iso(start).substring(0, 10)),
        )
        return id
    }

    private fun iso(i: Instant) = i.toString().removeSuffix("Z") + ".000Z" // whole-second instants only

    private suspend fun PowerSyncDatabase.sessionCount() =
        get("SELECT count(*) FROM manager_workoutsession") { it.getLong(0)!! }

    @Test
    fun reusesOpenSessionUnderFiveHours() = withStore { db, store ->
        // Across local midnight, so only the 5 h rule can apply (different local dates).
        val now = at("2026-11-02T03:00:00-05:00")
        val within = db.flutterSession(start = at("2026-11-01T22:01:00-05:00"), routineId = 7) // 4 h 59 m
        db.flutterSession(start = at("2026-11-01T21:59:00-05:00"), routineId = 8) // 5 h 01 m
        assertEquals(within, store.reusableSession(7, now))
        assertEquals(within, store.startOrJoin(day, now))
        assertNull("5 h 01 m is too old", store.reusableSession(8, now))
        assertEquals(2L, db.sessionCount())

        // An open session wins over a later, already ended one on the same day.
        val noon = at("2026-11-01T14:00:00-05:00")
        val open = db.flutterSession(start = at("2026-11-01T10:00:00-05:00"), routineId = 9)
        db.flutterSession(start = at("2026-11-01T12:00:00-05:00"), end = at("2026-11-01T12:30:00-05:00"), routineId = 9)
        assertEquals(open, store.reusableSession(9, noon))
        assertNull("another routine's session is not reused", store.reusableSession(10, noon))
    }

    @Test
    fun neverReusesAnEndedSession() = withStore { db, store ->
        // Ruling T13-session (Flutter 2.1.1 `_sessionIdFor`): an ended session is never logged into again,
        // not even on the same day and within 5 h.
        val ended = db.flutterSession(start = at("2026-11-01T17:00:00-05:00"), end = at("2026-11-01T17:30:00-05:00"))
        val now = at("2026-11-01T18:00:00-05:00")
        assertNull(store.reusableSession(7, now))
        val id = store.startOrJoin(day, now)
        assertNotEquals(ended, id)
        assertEquals(2L, db.sessionCount())
        assertEquals(listOf(ended), store.finishedToday(7, now))
        assertEquals("the new one is open, so it is joined", id, store.startOrJoin(day, now.plusSeconds(60)))
    }

    @Test
    fun reusesAnOpenSessionWithoutStartDatedToday() = withStore { db, store ->
        val id = "019a1000-0000-7123-8000-0000000000d1"
        db.execute(
            "INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, notes, date) VALUES (?, 7, 21, '2', '', ?)",
            listOf(id, "2026-11-01"),
        )
        assertEquals(id, store.reusableSession(7, at("2026-11-01T18:00:00-05:00")))
        assertNull(store.reusableSession(7, at("2026-11-02T08:00:00-05:00")))
    }

    /** History reader: a stop session an older release wrote (or the server still holds) is never joined. */
    @Test
    fun anOldStopSessionIsNeverJoinedAndNeverBlocks() = withStore { db, store ->
        val now = at("2026-11-01T09:00:00-05:00")
        val stopId = uuid7Tagged(now.toEpochMilli())
        db.execute(
            "INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, notes, datetime_start, datetime_end, date) VALUES (?, 7, NULL, '2', ?, ?, ?, ?)",
            listOf(stopId, "[coach-watch stop=symptoms]", now.toString(), now.toString(), "2026-11-01"),
        )
        assertEquals(null, store.reusableSession(7, now.plusSeconds(600)))
        val id = store.startOrJoin(day, now.plusSeconds(600))   // a new session, not the stop
        assertTrue(id != stopId)
        assertEquals(2L, db.get("SELECT count(*) FROM manager_workoutsession") { it.getLong(0)!! })
        assertTrue("an old stop is not a finished day either", store.finishedToday(7, now.plusSeconds(600)).none { it == stopId })
    }

    @Test
    fun createsWithDayIdAfterFiveHours() = withStore { db, store ->
        // Still open, but started yesterday evening, 11 h ago: neither rule applies.
        val stale = db.flutterSession(start = at("2026-10-31T20:00:00-04:00"))
        val now = at("2026-11-01T06:00:00-05:00")
        assertNull(store.reusableSession(7, now))
        val id = store.startOrJoin(day, now)
        assertNotEquals(stale, id)
        assertEquals('7', id[14])
        assertFalse("sessions are not tagged", isWatchTagged(id))
        val row = db.get("SELECT routine_id, day_id, datetime_start, datetime_end, date FROM manager_workoutsession WHERE id = ?", listOf(id)) {
            listOf(it.getLongOptional("routine_id"), it.getLongOptional("day_id"), it.getStringOptional("datetime_start"),
                it.getStringOptional("datetime_end"), it.getStringOptional("date"))
        }
        assertEquals(listOf<Any?>(7L, 21L, now.toString(), null, "2026-11-01"), row)
        assertEquals(2L, db.sessionCount())
    }

    @Test
    fun logSetWritesAllColumnsAndTagsId() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val e = day.entries.single()
        val logAt = start.plusSeconds(300)
        val id = store.logSet(sid, day, e, reps = 8.0, repsUnit = 1, weight = 62.5, weightUnit = 1, rir = 1.0, at = logAt)
        assertTrue(isWatchTagged(id))
        val row = db.get(
            "SELECT session_id, exercise_id, routine_id, slot_entry_id, iteration, repetitions, repetitions_unit_id, " +
                "repetitions_target, weight, weight_unit_id, weight_target, rir, rir_target, date FROM manager_workoutlog WHERE id = ?",
            listOf(id),
        ) {
            mapOf(
                "session_id" to it.getStringOptional("session_id"),
                "exercise_id" to it.getLongOptional("exercise_id"),
                "routine_id" to it.getLongOptional("routine_id"),
                "slot_entry_id" to it.getLongOptional("slot_entry_id"),
                "iteration" to it.getLongOptional("iteration"),
                "repetitions" to it.getDoubleOptional("repetitions"),
                "repetitions_unit_id" to it.getLongOptional("repetitions_unit_id"),
                "repetitions_target" to it.getDoubleOptional("repetitions_target"),
                "weight" to it.getDoubleOptional("weight"),
                "weight_unit_id" to it.getLongOptional("weight_unit_id"),
                "weight_target" to it.getDoubleOptional("weight_target"),
                "rir" to it.getDoubleOptional("rir"),
                "rir_target" to it.getDoubleOptional("rir_target"),
                "date" to it.getStringOptional("date"),
            )
        }
        assertEquals(
            mapOf(
                "session_id" to sid, "exercise_id" to 73L, "routine_id" to 7L, "slot_entry_id" to 300L, "iteration" to 2L,
                "repetitions" to 8.0, "repetitions_unit_id" to 1L, "repetitions_target" to 8.0, "weight" to 62.5,
                "weight_unit_id" to 1L, "weight_target" to 60.0, "rir" to 1.0, "rir_target" to 2.0, "date" to logAt.toString(),
            ),
            row,
        )
    }

    @Test
    fun sessionLogsFlowCarriesLogRows() = withStore { _, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val e = day.entries.single()
        val a = store.logSet(sid, day, e, 8.0, 1, 60.0, 1, 2.0, start.plusSeconds(60))
        val b = store.logSet(sid, day, e, 7.0, 1, 60.0, 1, null, start.plusSeconds(240))
        val logs = store.sessionLogs(sid).first()
        assertEquals(
            listOf(
                LogRow(a, 300, 73, 8.0, 60.0, 2.0, start.plusSeconds(60), weightUnit = 1, repsUnit = 1),
                LogRow(b, 300, 73, 7.0, 60.0, null, start.plusSeconds(240), weightUnit = 1, repsUnit = 1),
            ),
            logs,
        )
    }

    @Test
    fun sessionLogsCarryTheWeightUnit() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val e = day.entries.single()
        store.logSet(sid, day, e, 8.0, 1, 60.0, 2, 2.0, start.plusSeconds(60))
        db.execute(
            "INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id, iteration, repetitions, weight, date) " +
                "VALUES (?, ?, 73, 7, 300, 2, 8, 60, ?)",
            listOf(uuid7(start.plusSeconds(120).toEpochMilli()), sid, start.plusSeconds(120).toString()),
        )
        assertEquals(listOf(2, null), store.sessionLogs(sid).first().map { it.weightUnit })
    }

    @Test
    fun finishNeverClearsLaterEnd() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        suspend fun end() = db.get("SELECT datetime_end FROM manager_workoutsession WHERE id = ?", listOf(sid)) {
            it.getStringOptional("datetime_end") ?: "<null>"
        }
        store.finish(sid, start.plusSeconds(3600))
        assertEquals(start.plusSeconds(3600).toString(), end())
        store.finish(sid, start.plusSeconds(1800)) // an older end (e.g. a late watch tap) loses
        assertEquals(start.plusSeconds(3600).toString(), end())
        // An end written by the phone in Flutter's format is compared as an instant, not as text.
        db.execute("UPDATE manager_workoutsession SET datetime_end = ? WHERE id = ?", listOf("2026-11-01T23:30:00.000Z", sid))
        store.finish(sid, at("2026-11-01T18:20:00-05:00")) // 23:20Z < 23:30Z
        assertEquals("2026-11-01T23:30:00.000Z", end())
        store.finish(sid, start.plusSeconds(7200))
        assertEquals(start.plusSeconds(7200).toString(), end())
    }

    @Test
    fun finishLeavesUnparseableEnd() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        db.execute("UPDATE manager_workoutsession SET datetime_end = ? WHERE id = ?", listOf("not a time", sid))
        store.finish(sid, start.plusSeconds(3600))
        assertEquals("not a time", db.get("SELECT datetime_end FROM manager_workoutsession WHERE id = ?", listOf(sid)) { it.getString(0)!! })
    }

    @Test
    fun sessionDateIsLocalStartDate() = withStore { db, store ->
        val start = at("2026-11-01T23:40:00-05:00") // 2026-11-02T04:40Z
        val sid = store.startOrJoin(day, start)
        assertEquals("2026-11-01", db.get("SELECT date FROM manager_workoutsession WHERE id = ?", listOf(sid)) { it.getString(0)!! })
        // 00:20 the next local day is still the same open session (crosses midnight).
        assertEquals(sid, store.startOrJoin(day, at("2026-11-02T00:20:00-05:00")))
    }

    // ---- fix wave W-1/W-2: end markers in the same write as the end --------------------------

    @Test
    fun finishAppendsTheEndMarkerKeepingNotes() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        suspend fun row(): Pair<String?, String?> = db.get("SELECT notes, datetime_end FROM manager_workoutsession WHERE id = ?", listOf(sid)) {
            Pair(it.getStringOptional("notes"), it.getStringOptional("datetime_end"))
        }
        store.finish(sid, start.plusSeconds(600), ENDED_IDLE)
        assertEquals(ENDED_IDLE to start.plusSeconds(600).toString(), row())
        assertEquals("[coach-watch ended=idle]", ENDED_IDLE)
        store.finish(sid, start.plusSeconds(600), ENDED_IDLE)
        assertEquals("never twice", ENDED_IDLE, row().first)

        // Existing text (the phone's note) is kept; the marker follows it.
        val phone = db.flutterSession(start = at("2026-11-01T10:00:00-05:00"), notes = "felt good")
        store.finish(phone, at("2026-11-01T10:30:00-05:00"), ENDED_IDLE)
        assertEquals("felt good\n$ENDED_IDLE", db.get("SELECT notes FROM manager_workoutsession WHERE id = ?", listOf(phone)) { it.getStringOptional("notes") ?: "<null>" })

        // A plain finish leaves the notes alone.
        val plain = store.startOrJoin(day.copy(routineId = 8), at("2026-11-01T19:00:00-05:00"))
        store.finish(plain, at("2026-11-01T19:30:00-05:00"))
        assertEquals("<null>", db.get("SELECT notes FROM manager_workoutsession WHERE id = ?", listOf(plain)) { it.getStringOptional("notes") ?: "<null>" })
    }

    @Test
    fun theMarkerIsWrittenEvenWhenALaterEndWins() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        store.finish(sid, start.plusSeconds(3600))
        store.finish(sid, start.plusSeconds(600), ENDED_IDLE)
        assertEquals(ENDED_IDLE, db.get("SELECT notes FROM manager_workoutsession WHERE id = ?", listOf(sid)) { it.getStringOptional("notes") ?: "<null>" })
    }

    // ---- fix wave W-9: clock skew ------------------------------------------------------------

    @Test
    fun aStartUpToFiveMinutesAheadIsStillJoined() = withStore { db, store ->
        val now = at("2026-11-01T18:00:00-05:00")
        val ahead = db.flutterSession(start = now.plusSeconds(4 * 60 + 59), routineId = 7)
        db.flutterSession(start = now.plusSeconds(5 * 60 + 1), routineId = 8)
        assertEquals("phone clock 4:59 ahead: same session", ahead, store.reusableSession(7, now))
        assertNull("over 5 min ahead is not this session", store.reusableSession(8, now))
    }

    /**
     * e2e 20261026-181942/183742 (switchToPhoneAndBack): the phone ended the session with its clock a few
     * seconds ahead of the watch's. An end is an end whatever its skew (ruling T13-session): the watch
     * never offers an ended session for new logging, so a future end must not reopen it (W-9's "end
     * ahead = open" reverted; T13 N2 stays a documented residual).
     */
    @Test
    fun anEndAheadOfTheWatchClockIsStillAnEnd() = withStore { db, store ->
        val now = at("2026-11-01T18:00:00-05:00")
        val ended = db.flutterSession(start = at("2026-11-01T17:30:00-05:00"), end = now.plusSeconds(20), routineId = 7)
        assertNull("never offered for new logging", store.reusableSession(7, now))
        assertEquals("the day is done (read-only)", listOf(ended), store.finishedToday(7, now))
        assertNotEquals(ended, store.startOrJoin(day, now))
    }

    private suspend fun row(db: PowerSyncDatabase, id: String): Map<String, Any?> = db.get(
        "SELECT session_id, exercise_id, routine_id, slot_entry_id, iteration, repetitions, repetitions_unit_id, " +
            "repetitions_target, weight, weight_unit_id, weight_target, rir, rir_target, date FROM manager_workoutlog WHERE id = ?",
        listOf(id),
    ) {
        mapOf(
            "session_id" to it.getStringOptional("session_id"),
            "exercise_id" to it.getLongOptional("exercise_id"),
            "routine_id" to it.getLongOptional("routine_id"),
            "slot_entry_id" to it.getLongOptional("slot_entry_id"),
            "iteration" to it.getLongOptional("iteration"),
            "repetitions" to it.getDoubleOptional("repetitions"),
            "repetitions_unit_id" to it.getLongOptional("repetitions_unit_id"),
            "repetitions_target" to it.getDoubleOptional("repetitions_target"),
            "weight" to it.getDoubleOptional("weight"),
            "weight_unit_id" to it.getLongOptional("weight_unit_id"),
            "weight_target" to it.getDoubleOptional("weight_target"),
            "rir" to it.getDoubleOptional("rir"),
            "rir_target" to it.getDoubleOptional("rir_target"),
            "date" to it.getStringOptional("date"),
        )
    }

    private suspend fun PowerSyncDatabase.crudCount() = get("SELECT count(*) FROM ps_crud") { it.getLong(0)!! }

    private suspend fun PowerSyncDatabase.crudCountFor(id: String) =
        get("SELECT count(*) FROM ps_crud WHERE json_extract(data, '$.id') = ?", listOf(id)) { it.getLong(0)!! }

    private suspend fun PowerSyncDatabase.drainCrud() {
        while (true) { val t = getNextCrudTransaction() ?: break; t.complete(null) }
    }

    @Test
    fun anUpdateChangesOnlyTheGivenFields() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val e = day.entries.single()
        val id = store.logSet(sid, day, e, 8.0, 1, 62.5, 1, 1.0, start.plusSeconds(60))
        val before = row(db, id)
        assertEquals(LogUpdate.WRITTEN, store.updateLog(sid, id, 1, 1, LogChange(weight = 65.0)))
        assertEquals(before + ("weight" to 65.0), row(db, id))
        assertEquals(1L, db.get("SELECT count(*) FROM manager_workoutlog") { it.getLong(0)!! })
    }

    @Test
    fun anUpdateIsOnePatchOfTheChangedColumns() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val id = store.logSet(sid, day, day.entries.single(), 8.0, 1, 62.5, 1, 1.0, start.plusSeconds(60))
        db.drainCrud()
        store.updateLog(sid, id, 1, 1, LogChange(reps = 9.0, weight = 62.5))
        val tx = db.getNextCrudTransaction()!!
        assertEquals(1, tx.crud.size)
        tx.crud.single().let {
            assertEquals(com.powersync.db.crud.UpdateType.PATCH, it.op)
            assertEquals("manager_workoutlog", it.table)
            assertEquals(id, it.id)
            assertEquals(setOf("repetitions"), it.opData!!.keys)
        }
    }

    @Test
    fun anEmptyChangeWritesNothing() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val id = store.logSet(sid, day, day.entries.single(), 8.0, 1, 62.5, 1, 1.0, start.plusSeconds(60))
        val n = db.crudCount()
        assertTrue(LogChange().isEmpty)
        assertEquals(LogUpdate.UNCHANGED, store.updateLog(sid, id, 1, 1, LogChange()))
        assertEquals(n, db.crudCount())
    }

    @Test
    fun anUpdateToTheCurrentValuesWritesNothing() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val id = store.logSet(sid, day, day.entries.single(), 8.0, 1, 62.5, 1, 1.0, start.plusSeconds(60))
        val n = db.crudCount()
        assertEquals(LogUpdate.UNCHANGED, store.updateLog(sid, id, 1, 1, LogChange(reps = 8.0, weight = 62.5)))
        assertEquals(n, db.crudCount())
    }

    @Test
    fun anUpdateOfAMissingRowWritesNothing() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val n = db.crudCount()
        assertEquals(LogUpdate.MISSING, store.updateLog(sid, uuid7(1), 1, 1, LogChange(reps = 9.0)))
        assertEquals(n, db.crudCount())
    }

    @Test
    fun anUpdateNeverTouchesAnotherSessionsRow() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val a = store.startOrJoin(day, start)
        val id = store.logSet(a, day, day.entries.single(), 8.0, 1, 62.5, 1, 1.0, start.plusSeconds(60))
        val b = db.flutterSession(start.plusSeconds(10 * 3600), routineId = 8)
        val before = row(db, id)
        val n = db.crudCount()
        assertEquals(LogUpdate.MISSING, store.updateLog(b, id, 1, 1, LogChange(reps = 9.0)))
        assertEquals(before, row(db, id))
        assertEquals(n, db.crudCount())
    }

    @Test
    fun anUpdateOfARowWhoseRepsUnitChangedWritesNothing() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val id = store.logSet(sid, day, day.entries.single(), 8.0, 1, 62.5, 1, 1.0, start.plusSeconds(60))
        db.execute("UPDATE manager_workoutlog SET repetitions_unit_id = 4 WHERE id = ?", listOf(id))
        val before = row(db, id)
        val n = db.crudCountFor(id)
        assertEquals(LogUpdate.MISSING, store.updateLog(sid, id, 1, 1, LogChange(reps = 9.0)))
        assertEquals(before, row(db, id))
        assertEquals(n, db.crudCountFor(id))
    }

    @Test
    fun anUpdateOfARowWhoseUnitChangedWritesNothing() = withStore { db, store ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = store.startOrJoin(day, start)
        val id = store.logSet(sid, day, day.entries.single(), 8.0, 1, 62.5, 2, 1.0, start.plusSeconds(60))
        db.execute("UPDATE manager_workoutlog SET weight_unit_id = 1 WHERE id = ?", listOf(id))
        val before = row(db, id)
        val n = db.crudCountFor(id)
        assertEquals(LogUpdate.MISSING, store.updateLog(sid, id, 2, 1, LogChange(weight = 65.0)))
        assertEquals(before, row(db, id))
        assertEquals(n, db.crudCountFor(id))
    }
}
