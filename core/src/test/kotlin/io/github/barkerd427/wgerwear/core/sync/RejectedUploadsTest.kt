package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class RejectedUploadsTest {
    private val t0 = Instant.parse("2026-11-01T10:00:00Z")

    private fun rejection(key: String, error: String = "e") =
        CrudRejection(key, "manager_workoutsession", "s1", "PUT", """{"table":"manager_workoutsession","data":{"id":"s1"}}""", error, 200)

    private suspend fun PowerSyncDatabase.errors() = getAll("SELECT error FROM upload_rejected ORDER BY id") { it.getString(0)!! }

    @Test
    fun parkTwiceWithTheSameKeyKeepsOneRowWithTheLatestError() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val rejected = RejectedUploads(db, MutableClock(t0))
        rejected.park(rejection("k", "a"))
        rejected.park(rejection("k", "b"))
        assertEquals(1L, rejected.count())
        assertEquals(listOf("b"), db.errors())
        db.close()
    }

    @Test
    fun sqlCharactersAreInert() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val nasty = "'); DROP TABLE kv;--\n"
        kvSet(db, "x", "1")
        RejectedUploads(db, MutableClock(t0)).park(rejection("k", nasty))
        assertEquals(listOf(nasty), db.errors())
        assertEquals("1", kvGet(db, "x"))
        db.close()
    }

    @Test
    fun aParkedRowOlderThanThirtyDaysIsPurged() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val clock = MutableClock(t0)
        val rejected = RejectedUploads(db, clock)
        rejected.park(rejection("old"))
        clock.now = t0.plus(Duration.ofDays(2))
        rejected.park(rejection("newer"))
        clock.now = t0.plus(Duration.ofDays(31))
        assertEquals(1, rejected.purge())
        assertEquals(1L, rejected.count())
        clock.now = t0.plus(Duration.ofDays(29))
        assertEquals(0, rejected.purge())
        db.close()
    }

    @Test
    fun truncationNeverSplitsASurrogatePair() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        // 499 chars then a 2-char emoji: a plain take(500) would keep a lone high surrogate.
        val error = "x".repeat(499) + "\uD83D\uDE00" + "tail"
        RejectedUploads(db, MutableClock(t0)).park(rejection("k", error))
        val stored = db.errors().single()
        assertEquals("x".repeat(499), stored)
        assertEquals(stored, String(stored.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        db.close()
    }

    @Test
    fun watchCountFollowsParkAndPurge() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val clock = MutableClock(t0)
        val rejected = RejectedUploads(db, clock)
        val seen = mutableListOf<Long>()
        val job = launch { rejected.watchCount().collect { seen += it } }
        awaitUntil(what = "initial 0") { seen.lastOrNull() == 0L }
        rejected.park(rejection("a"))
        awaitUntil(what = "count 1") { seen.lastOrNull() == 1L }
        clock.now = t0.plus(Duration.ofDays(31))
        rejected.purge()
        awaitUntil(what = "count back to 0") { seen.lastOrNull() == 0L && seen.contains(1L) }
        job.cancel()
        db.close()
    }
}
