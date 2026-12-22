package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.model.Today
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayReaderTest {
    private val zone = ZoneId.of("America/New_York")
    private val now = Instant.parse("2026-11-01T15:00:00Z") // 10:00 local, Sunday 2026-11-01

    private val plan = """[
      {"iteration":1,"date":"2026-11-01","label":null,"day":{"id":21,"name":"Push A","description":"","is_rest":false},
       "slots":[{"sets":[
         {"slot_entry_id":300,"exercise":73,"sets":1,"weight":"60","repetitions":"8","type":"normal"},
         {"slot_entry_id":300,"exercise":73,"sets":1,"weight":"60","repetitions":"8","type":"normal"}]}]},
      {"iteration":1,"date":"2026-11-02","label":null,"day":{"id":22,"name":"Rest","is_rest":true},"slots":[]}
    ]"""

    private fun withReader(test: suspend CoroutineScope.(PowerSyncDatabase, TodayReader, MutableClock) -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val clock = MutableClock(now, zone)
        val cache = RoutineCache(HttpClient(MockEngine { error("no HTTP") }), "http://wger.test", FakeTokens(), db, clock)
        try {
            test(db, TodayReader(db, cache, clock, zone), clock)
        } finally {
            db.close()
        }
    }

    private suspend fun PowerSyncDatabase.routine(id: Long = 7, start: String = "2026-10-01", end: String = "2026-12-31", created: String = "2026-09-30T12:00:00Z") =
        execute(
            "INSERT INTO manager_routine (id, name, description, created, start, \"end\", is_template, is_public, fit_in_week) VALUES (?, 'R', '', ?, ?, ?, 0, 0, 0)",
            listOf(id.toString(), created, start, end),
        )

    private suspend fun PowerSyncDatabase.cachePlan(fetchedAt: Instant, json: String = plan) =
        execute("INSERT INTO routine_cache (id, json, fetched_at) VALUES ('7', ?, ?)", listOf(json, fetchedAt.toString()))

    @Test
    fun workoutWithFirstExerciseAndStaleFlag() = withReader { db, reader, clock ->
        db.routine()
        db.cachePlan(now.minusSeconds(60))
        db.execute("INSERT INTO exercise_names (id, name) VALUES ('73', 'Bench press')")
        val v = reader.read()
        assertTrue(v.today is Today.Workout)
        assertEquals("Push A", (v.today as Today.Workout).day.label)
        assertFalse((v.today as Today.Workout).stale)
        assertEquals("Bench press", v.firstExercise)
        assertFalse(v.done)
        assertEquals(7L, reader.currentRoutineId())
        clock.now = now.plusSeconds(2 * 3600)
        assertTrue((reader.read().today as Today.Workout).stale)
    }

    @Test
    fun doneWhenTodaysSessionForTheDayHasEverySet() = withReader { db, reader, _ ->
        db.routine()
        db.cachePlan(now)
        db.execute(
            "INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, datetime_start, date) VALUES ('s1', 7, 21, '2', ?, '2026-11-01')",
            listOf(now.minusSeconds(1800).toString()),
        )
        fun log(id: String) = "INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id, date) VALUES ('$id', 's1', 73, 7, 300, '${now}')"
        db.execute(log("l1"))
        assertFalse(reader.read().done) // 1 of 2 sets
        db.execute(log("l2"))
        assertTrue(reader.read().done)
    }

    @Test
    fun yesterdaysOrOtherDaysSessionIsNotDone() = withReader { db, reader, _ ->
        db.routine()
        db.cachePlan(now)
        db.execute("INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, date) VALUES ('s0', 7, 21, '2', '2026-10-31')")
        db.execute("INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, date) VALUES ('s2', 7, 99, '2', '2026-11-01')")
        assertFalse(reader.read().done)
    }

    @Test
    fun restAndNoPlan() = withReader { db, reader, clock ->
        assertEquals(Today.NoPlan(false), reader.read().today)
        db.routine()
        db.cachePlan(now)
        clock.now = Instant.parse("2026-11-02T15:00:00Z")
        assertTrue(reader.read().today is Today.Rest)
    }

    @Test
    fun malformedRowsMakeNoPlanPartlyUnreadable() = withReader { db, reader, _ ->
        db.routine()
        // A routine row with an unreadable start date, and a cached plan whose only day is malformed.
        db.execute("INSERT INTO manager_routine (id, name, start, \"end\", created, is_template) VALUES ('8', 'X', 'soon', '2026-12-31', '2026-09-30T12:00:00Z', 0)")
        db.cachePlan(now, """[{"iteration":1,"label":"broken"}]""")
        assertEquals(Today.NoPlan(partlyUnreadable = true), reader.read().today)
    }
}
