package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.getLong
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.model.target
import io.github.barkerd427.wgerwear.core.uuid.isWatchTagged
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Watch and phone as two real PowerSync clients of one fake wger/PowerSync service ([FakeWger]):
 * uploads go through [WgerConnector] to the fake's upload endpoint, downloads come back over the
 * PowerSync sync stream protocol. Review focus 1: one session, no lost logs, the same current set on
 * both, an end time never cleared by an older write.
 */
class PhoneSimulatorTest {
    private val zone = ZoneId.of("America/New_York")
    private val bench = SlotEntryPlan(300, 73, 0, "normal", 3, target(weight = 60.0), "")
    private val squat = SlotEntryPlan(301, 615, 1, "normal", 3, target(weight = 80.0), "")
    private val day = DayPlan(7, 21, 2, LocalDate.parse("2026-11-01"), "Push", false, "", listOf(bench, squat))

    private fun at(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    private class Rig(val fake: FakeWger, val watchDb: PowerSyncDatabase, val watch: GymStore, val phone: Phone) {
        val watchConnector = WgerConnector(fake.rest, "https://wger.example", FakeTokens(), onRejected = {})
        val phoneConnector = WgerConnector(fake.rest, "https://wger.example", FakeTokens(), onRejected = {})
        suspend fun connectWatch() = watchDb.connectFake(fake, watchConnector, watch = true)
        suspend fun connectPhone() = phone.db.connectFake(fake, phoneConnector, watch = false)
        fun serverSessions() = fake.table("manager_workoutsession")
        fun serverLogs() = fake.table("manager_workoutlog")
    }

    private fun rig(test: suspend CoroutineScope.(Rig) -> Unit) = runBlocking {
        val fake = FakeWger()
        val watchDb = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val phoneDb = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        try {
            test(Rig(fake, watchDb, GymStore(watchDb, Clock.system(zone), zone), Phone(phoneDb, zone)))
        } finally {
            watchDb.disconnect()
            phoneDb.disconnect()
            watchDb.close()
            phoneDb.close()
        }
    }

    @Test
    fun connectWatchSubscribesWatchGymWithoutDefaults() = rig { r ->
        r.connectWatch()
        awaitUntil(what = "sync request") { r.fake.syncRequests.isNotEmpty() }
        val streams = r.fake.syncRequests.first()["streams"]!!.jsonObject
        assertFalse(streams["include_defaults"]!!.jsonPrimitive.boolean)
        val subs = streams["subscriptions"]!!.jsonArray
        assertEquals(1, subs.size)
        assertEquals(WATCH_STREAM, subs.single().jsonObject["stream"]!!.jsonPrimitive.content)
        assertEquals("watch_gym", WATCH_STREAM)
    }

    @Test
    fun watchStartsPhoneJoinsSameSession() = rig { r ->
        val start = at("2026-11-01T17:00:00-05:00")
        val sid = r.watch.startOrJoin(day, start)
        r.watch.logSet(sid, day, bench, 8.0, 1, 60.0, 1, 2.0, start.plusSeconds(120))
        r.connectWatch()
        r.connectPhone()
        awaitUntil(what = "phone sees watch session") { r.phone.session(sid) != null && r.phone.logs(sid).size == 1 }

        val joined = r.phone.gymSession(7, 21, start.plusSeconds(600))
        assertEquals(sid, joined)
        r.phone.logSet(sid, 7, 300, 73, 2, 8.0, 60.0, start.plusSeconds(700))
        awaitUntil(what = "watch sees phone log") { r.watch.sessionLogs(sid).first().size == 2 }

        assertEquals(setOf(sid), r.serverSessions().keys)
        assertEquals(2, r.serverLogs().size)
        val watchStep = currentStep(day, r.watch.sessionLogs(sid).first())
        assertEquals(Step(bench, 3, 3), watchStep)
        assertEquals(watchStep, currentStep(day, r.phone.logs(sid)))
    }

    @Test
    fun phoneEndsTheWatchStartsItsOwnSessionAndNeverMovesThePhoneEnd() = rig { r ->
        // Ruling T13-session: an ended session is never logged into again (Flutter 2.1.1 `_sessionIdFor`)
        val start = at("2026-11-01T08:00:00-05:00")
        val sid = r.phone.gymSession(7, 21, start)
        r.phone.logSet(sid, 7, 300, 73, 2, 8.0, 60.0, start.plusSeconds(300))
        r.phone.endSession(sid, at("2026-11-01T09:00:00-05:00"))
        r.connectPhone()
        r.connectWatch()
        awaitUntil(what = "watch sees ended phone session") {
            r.watchDb.getOptional("SELECT datetime_end FROM manager_workoutsession WHERE id = ?", listOf(sid)) { it.getString(0) ?: "" }.isNullOrEmpty().not()
        }

        val evening = at("2026-11-01T18:00:00-05:00")
        val own = r.watch.startOrJoin(day, evening)
        assertTrue("a new session, not the phone's ended one", own != sid)
        r.watch.logSet(own, day, bench, 8.0, 1, 60.0, 1, 2.0, evening.plusSeconds(60))
        r.watch.finish(sid, at("2026-11-01T08:45:00-05:00")) // older than the phone's end: ignored
        awaitUntil(what = "phone sees the watch session") { r.phone.logs(own).size == 1 }
        // the phone's next set after 18:00 lands in the watch's open session (its own rule)
        assertEquals(own, r.phone.gymSession(7, 21, evening.plusSeconds(120)))

        assertEquals(setOf(sid, own), r.serverSessions().keys)
        assertEquals("2026-11-01T14:00:00.000Z", r.serverSessions().getValue(sid).str("datetime_end"))
        assertEquals("2026-11-01T14:00:00.000Z", r.phone.session(sid)!!["end"])
        assertEquals(1, r.phone.logs(sid).size)
    }

    @Test
    fun offlineWatchQueuesThenConverges() = rig { r ->
        val start = at("2026-11-01T17:00:00-05:00")
        r.connectWatch()
        r.connectPhone()
        val sid = r.watch.startOrJoin(day, start)
        awaitUntil(what = "phone sees session") { r.phone.session(sid) != null }

        r.watchDb.disconnect() // 20 minutes without a connection
        r.watch.logSet(sid, day, bench, 8.0, 1, 60.0, 1, 2.0, start.plusSeconds(60))
        r.watch.logSet(sid, day, bench, 8.0, 1, 60.0, 1, 2.0, start.plusSeconds(240))
        r.watch.logSet(sid, day, bench, 7.0, 1, 60.0, 1, 1.0, start.plusSeconds(420))
        assertEquals(sid, r.phone.gymSession(7, 21, start.plusSeconds(500)))
        r.phone.logSet(sid, 7, 301, 615, 2, 5.0, 80.0, start.plusSeconds(600))
        r.phone.logSet(sid, 7, 301, 615, 2, 5.0, 80.0, start.plusSeconds(800))
        awaitUntil(what = "phone logs on server") { r.serverLogs().size == 2 }

        r.connectWatch()
        awaitUntil(what = "converged") {
            r.serverLogs().size == 5 && r.watch.sessionLogs(sid).first().size == 5 && r.phone.logs(sid).size == 5
        }
        assertEquals(setOf(sid), r.serverSessions().keys)
        assertEquals(3, r.serverLogs().keys.count(::isWatchTagged))
        val step = currentStep(day, r.watch.sessionLogs(sid).first())
        assertEquals(Step(squat, 3, 3), step)
        assertEquals(step, currentStep(day, r.phone.logs(sid)))
    }

    @Test
    fun sameSetLoggedOnBothKeepsBothRows() = rig { r ->
        val start = at("2026-11-01T17:00:00-05:00")
        r.connectWatch()
        r.connectPhone()
        val sid = r.watch.startOrJoin(day, start)
        awaitUntil(what = "phone sees session") { r.phone.session(sid) != null }
        val setAt = start.plusSeconds(120)
        val w = r.watch.logSet(sid, day, bench, 8.0, 1, 60.0, 1, 2.0, setAt)
        val p = r.phone.logSet(sid, 7, 300, 73, 2, 8.0, 60.0, setAt)
        awaitUntil(what = "both rows everywhere") {
            r.serverLogs().keys == setOf(w, p) && r.watch.sessionLogs(sid).first().size == 2 && r.phone.logs(sid).size == 2
        }
        assertTrue(isWatchTagged(w))
        assertEquals(Step(bench, 3, 3), currentStep(day, r.watch.sessionLogs(sid).first()))
        assertEquals(1, r.serverSessions().size)
    }

    @Test
    fun aLaterSyncRunWaitsForTheCheckpointOfItsOwnConnection() = rig { r ->
        r.connectWatch()
        r.watchDb.waitForFirstSync()
        r.watchDb.disconnect()
        // the coach republishes while the watch is offline
        synchronized(r.fake) {
            r.fake.rows.getOrPut("manager_routine") { linkedMapOf() }["9"] =
                JsonObject(mapOf("name" to JsonPrimitive("Coach W44 r2"), "is_template" to JsonPrimitive(0)))
        }
        assertEquals("waitForFirstSync would return at once", true, r.watchDb.currentStatus.hasSynced)
        val before = r.watchDb.currentStatus.lastSyncedAt
        r.connectWatch()
        r.watchDb.awaitCheckpointAfter(before)
        assertEquals(1L, r.watchDb.get("SELECT count(*) AS n FROM manager_routine WHERE id = '9'") { it.getLong("n") })
    }
}
