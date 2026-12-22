package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.hr.HrDevice
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.entry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadBacklogTest {
    private val t0 = Instant.parse("2026-11-01T10:00:00Z")

    private fun day(routine: Long) = DayPlan(routine, routine * 10, 1, LocalDate.parse("2026-11-01"), "Push", false, "", listOf(entry(id = 300, exerciseId = 73)))

    private inner class Rig(val db: PowerSyncDatabase, val clock: MutableClock, val enabled: Boolean) {
        val engine = MockEngine { respond("""{"status": "ok!"}""", HttpStatusCode.OK, jsonHeaders) }
        val health = SyncHealth(db, clock)
        val rejected = RejectedUploads(db, clock)
        val store = GymStore(db, clock, ZoneId.of("UTC"))
        val sink = HrSink(db, HttpClient(engine), "https://wger.example", FakeTokens(), clock, enabled, HrDevice("v", "m", "a"), health)
        val reader = BacklogReader(db, sink, health, rejected, clock)
        val connector = WgerConnector(HttpClient(engine), "https://wger.example", FakeTokens(), health, onRejected = {})

        suspend fun start(routine: Long): String = store.startOrJoin(day(routine), clock.instant())
        suspend fun set(session: String, routine: Long = 1): String =
            store.logSet(session, day(routine), day(routine).entries.single(), 8.0, 1, 60.0, 1, 2.0, clock.instant())
        suspend fun hr(session: String?, kind: String, tMs: Long) = sink.buffer(session, kind, HrSample(Instant.ofEpochMilli(tMs), 120))
        suspend fun uploadAll() {
            while (db.getNextCrudTransaction() != null) connector.uploadData(db)
        }
    }

    private fun rig(enabled: Boolean = true, test: suspend CoroutineScope.(Rig) -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        try {
            test(Rig(db, MutableClock(t0), enabled))
        } finally {
            db.close()
        }
    }

    @Test
    fun twoLoggedSetsAndTheirSessionCount() = rig { r ->
        val s = r.start(1)
        r.set(s)
        r.set(s)
        assertEquals(UploadBacklog(sets = 2, otherRows = 1, hr = 0, rejected = 0, problem = null), r.reader.read())
    }

    @Test
    fun anEditedSetCountsOnce() = rig { r ->
        val s = r.start(1)
        val log = r.set(s)
        r.db.execute("UPDATE manager_workoutlog SET repetitions = 9 WHERE id = ?", listOf(log))
        assertTrue("the edit is a second queue entry", r.db.get("SELECT count(*) FROM ps_crud") { it.getLong(0) ?: 0L } >= 2)
        assertEquals(1L, r.reader.read().sets)
    }

    @Test
    fun anEditOfAnUploadedSetCountsAsOneWaiting() = rig { r ->
        val s = r.start(1)
        val log = r.set(s)
        r.uploadAll()
        assertEquals(0L, r.reader.read().sets)
        assertEquals(LogUpdate.WRITTEN, r.store.updateLog(s, log, 1, 1, LogChange(reps = 9.0)))
        assertEquals(1L, r.reader.read().sets)
        r.uploadAll()
        assertEquals(0L, r.reader.read().sets)
    }

    @Test
    fun refusedHrRowsAreNotPending() = rig { r ->
        r.hr("s", "workout", 1_000)
        r.hr("s", "workout", 6_000)
        r.db.execute("UPDATE hr_buffer SET status = 'refused' WHERE t = 6000")
        assertEquals(1L, r.reader.read().hr)
    }

    @Test
    fun aDisabledSinkHasNoPendingHr() = rig(enabled = false) { r ->
        r.hr("s", "workout", 1_000)
        r.hr("s", "workout", 6_000)
        val b = r.reader.read()
        assertEquals(0L, b.hr)
        assertFalse(b.pending)
    }

    @Test
    fun watchEmitsZeroAfterTheQueueUploads() = rig { r ->
        r.start(1)
        var latest: UploadBacklog? = null
        val job = launch { r.reader.watch(tickMs = 50).collect { latest = it } }
        awaitUntil(what = "the queued row") { latest?.pending == true }
        r.uploadAll()
        awaitUntil(what = "an empty backlog") { latest?.pending == false }
        job.cancel()
    }

    /** Task 7: a change that leaves every table's row count equal (a row going pending -> refused) still re-emits. */
    @Test
    fun watchEmitsWhenAnHrRowIsRefusedWithEqualCounts() = rig { r ->
        r.hr("s", "workout", 1_000)
        kvSet(r.db, HrSink.KV_REFUSED, "1")
        var latest: UploadBacklog? = null
        // No periodic re-read can mask a missed change: only the table watch can bring the new value.
        val job = launch { r.reader.watch(tickMs = 3_600_000).collect { latest = it } }
        awaitUntil(what = "the first backlog") { latest?.hr == 1L }
        r.db.execute("UPDATE hr_buffer SET status = 'refused'")
        kvSet(r.db, HrSink.KV_REFUSED, "2")
        awaitUntil(timeoutMs = 5_000, what = "the refusal") { latest.let { it != null && it.hrRefused == 2L && it.hr == 0L } }
        job.cancel()
    }

    @Test
    fun theProblemFollowsThePendingQueue() = rig { r ->
        r.health.failed(SyncQueue.CRUD, SyncProblem.UNREACHABLE)
        r.health.failed(SyncQueue.HR, SyncProblem.SERVER_ERROR)
        assertNull(r.reader.read().problem)
        r.hr("s", "workout", 1_000)
        assertEquals(SyncProblem.SERVER_ERROR, r.reader.read().problem)
        r.start(1)
        assertEquals(SyncProblem.UNREACHABLE, r.reader.read().problem)
    }

    @Test
    fun theParkedCountIsCarried() = rig { r ->
        r.rejected.park(CrudRejection("k", "manager_workoutsession", "s1", "PUT", "{}", "e", 200))
        val b = r.reader.read()
        assertEquals(1L, b.rejected)
        assertFalse(b.pending)
    }

    @Test
    fun theHrRefusedCountIsCarried() = rig { r ->
        assertEquals(0L, r.reader.read().hrRefused)
        kvSet(r.db, HrSink.KV_REFUSED, "2")
        val b = r.reader.read()
        assertEquals(2L, b.hrRefused)
        assertEquals(0L, b.rejected)
        kvSet(r.db, HrSink.KV_REFUSED, "x")
        assertEquals(0L, r.reader.read().hrRefused)
    }

    @Test
    fun theHrExpiredCountIsCarried() = rig { r ->
        assertEquals(0L, r.reader.read().hrExpired)
        kvSet(r.db, HrSink.KV_EXPIRED, "4")
        assertEquals("no timestamp", 0L, r.reader.read().hrExpired)
        kvSet(r.db, HrSink.KV_EXPIRED_AT, r.clock.instant().minus(Duration.ofDays(1)).toEpochMilli().toString())
        assertEquals(4L, r.reader.read().hrExpired)
        kvSet(r.db, HrSink.KV_EXPIRED, "x")
        assertEquals(0L, r.reader.read().hrExpired)
    }

    @Test
    fun theExpiredNoticeClearsAfterThirtyDays() = rig { r ->
        kvSet(r.db, HrSink.KV_EXPIRED, "4")
        kvSet(r.db, HrSink.KV_EXPIRED_AT, t0.toEpochMilli().toString())
        r.clock.now = t0.plus(Duration.ofDays(29))
        assertEquals(4L, r.reader.read().hrExpired)
        r.clock.now = t0.plus(Duration.ofDays(30))
        assertEquals(0L, r.reader.read().hrExpired)
    }

    @Test
    fun crudIdsAreNeverReused() = rig { r ->
        val s = r.start(1)
        r.set(s)
        val noted = r.reader.crudMark()
        assertTrue(noted > 0)
        r.uploadAll()
        assertEquals(0L, r.reader.crudMark())
        r.set(s)
        assertTrue(r.reader.crudMark() > noted)
        assertEquals(0L, r.reader.crudLeftUpTo(noted))
        assertEquals(1L, r.reader.crudLeftUpTo(Long.MAX_VALUE))
    }

    @Test
    fun theWorkoutScopeCountsOnlyItsOwnRows() = rig { r ->
        val a = r.start(1)
        r.set(a, 1)
        val mark = r.reader.crudMark()
        val b = r.start(2)
        r.set(b, 2)
        r.set(b, 2)
        for (i in 0 until 3) r.hr(b, "workout", 1_000L + i * 5_000)
        for (i in 0 until 2) r.hr(a, "workout", 100_000L + i * 5_000)
        assertEquals(ScopeWaiting(crud = 3, hr = 3), r.reader.waiting(BacklogScope.Workout(b, mark)))
        val all = r.reader.read()
        assertEquals("A's rows count in the whole backlog", 3L to 2L, all.sets to all.otherRows)
        r.connector.uploadData(r.db) // A's session row
        r.connector.uploadData(r.db) // A's set
        assertEquals(ScopeWaiting(crud = 3, hr = 3), r.reader.waiting(BacklogScope.Workout(b, mark)))
    }

    @Test
    fun theWorkoutScopeStopsAtTheNextSession() = rig { r ->
        val markB = r.reader.crudMark()
        val b = r.start(2)
        r.set(b, 2)
        r.set(b, 2)
        val markC = r.reader.crudMark()
        val c = r.start(3)
        r.set(c, 3)
        assertEquals(3L, r.reader.waiting(BacklogScope.Workout(b, markB, crudUpTo = markC)).crud)
        assertEquals(5L, r.reader.waiting(BacklogScope.Workout(b, markB)).crud)
    }

    @Test
    fun theRecordingScopeCountsOnlyItsHeartRate() = rig { r ->
        val from = 1_000_000L
        r.set(r.start(1))
        r.hr("sess", "talk_test", from + 1_000)
        r.hr(null, "talk_test", from - 60_000)
        r.hr(null, "talk_test", from - 11_000)
        r.hr(null, "talk_test", from)
        r.hr(null, "talk_test", from + 5_000)
        r.hr(null, "talk_test", from + 10_000)
        r.hr(null, "workout", from + 1_000) // another kind
        assertEquals(ScopeWaiting(0, 3), r.reader.waiting(BacklogScope.Recording("talk_test", from)))
    }

    @Test
    fun theRecordingScopeAllowsTheFirstBucketsSkew() = rig { r ->
        val from = 1_000_000L
        r.hr(null, "talk_test", from - 10_000)
        r.hr(null, "talk_test", from - 1_000)
        r.hr(null, "talk_test", from + 1_000)
        r.hr(null, "talk_test", from - 10_001)
        assertEquals(3L, r.reader.waiting(BacklogScope.Recording("talk_test", from)).hr)
    }

    @Test
    fun aDisabledSinkScopesNoHeartRate() = rig(enabled = false) { r ->
        val b = r.start(1)
        r.set(b)
        r.hr(b, "workout", 1_000)
        r.hr(null, "talk_test", 2_000)
        assertEquals(0L, r.reader.waiting(BacklogScope.Recording("talk_test", 0)).hr)
        assertEquals(ScopeWaiting(crud = 2, hr = 0), r.reader.waiting(BacklogScope.Workout(b, 0)))
    }
}
