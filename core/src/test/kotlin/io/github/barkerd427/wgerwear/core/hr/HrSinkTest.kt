package io.github.barkerd427.wgerwear.core.hr

import com.powersync.PowerSyncDatabase
import com.powersync.db.getString
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.entry
import io.github.barkerd427.wgerwear.core.session.SessionHr
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import io.github.barkerd427.wgerwear.core.sync.FakeTokens
import io.github.barkerd427.wgerwear.core.sync.GymStore
import io.github.barkerd427.wgerwear.core.sync.EndlessBody
import io.github.barkerd427.wgerwear.core.sync.MutableClock
import io.github.barkerd427.wgerwear.core.sync.NotJsonAnswerException
import io.github.barkerd427.wgerwear.core.sync.SyncHealth
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.SyncQueue
import io.github.barkerd427.wgerwear.core.sync.UploadHttpException
import io.github.barkerd427.wgerwear.core.sync.WgerConnector
import io.github.barkerd427.wgerwear.core.sync.jsonHeaders
import io.github.barkerd427.wgerwear.core.sync.kvGet
import io.github.barkerd427.wgerwear.core.sync.kvSet
import io.github.barkerd427.wgerwear.core.sync.wgerWatchSchema
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HrSinkTest {
    private val t0 = Instant.parse("2026-11-01T22:00:00Z")
    private val device = HrDevice(vendor = "Google", model = "Pixel Watch 3", app = "wger-wear/0.1.0")
    private val uuid7Re = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    // Recorded on the local stack (family-assistant scripts/watch-e2e/README.md, Task 1/3 Step 7b).
    private val okBody = """{"status": "ok!"}"""
    private val duplicateBody =
        """{"error": "Validation failed", "details": {"non_field_errors": ["The fields category, source, external_id must make a unique set."]}}"""
    private val deviceRefusedBody =
        """{"error": "Validation failed", "details": {"source": ["\"device\" is not a valid choice."]}}"""

    /** Fake wger: measurement categories over REST and the PowerSync upload endpoint. */
    private class Server {
        val categories = mutableListOf<Pair<Int, String>>()
        var hideCategoriesOnce = false
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val uploads = mutableListOf<JsonObject>()
        val uploadAuth = mutableListOf<String?>()
        val stored = linkedMapOf<String, JsonObject>() // external_id -> data
        val replies = ArrayDeque<Pair<HttpStatusCode, String>>()

        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += req.method to path
            when (path) {
                "/api/v2/measurement-category/" -> when (req.method) {
                    HttpMethod.Get -> {
                        assertEquals("heart_rate", req.url.parameters["metric_type"])
                        val visible = if (hideCategoriesOnce) emptyList() else categories
                        hideCategoriesOnce = false
                        val results = visible.joinToString(",") { (id, type) -> """{"id":$id,"name":"Heart rate","unit":"bpm","metric_type":"$type"}""" }
                        respond("""{"count":${visible.size},"next":null,"previous":null,"results":[$results]}""", HttpStatusCode.OK, jsonHeaders)
                    }
                    HttpMethod.Post -> {
                        val body = Json.parseToJsonElement((req.body as TextContent).text).jsonObject
                        assertEquals("Heart rate", body["name"]!!.jsonPrimitive.content)
                        assertEquals("bpm", body["unit"]!!.jsonPrimitive.content)
                        assertEquals("heart_rate", body["metric_type"]!!.jsonPrimitive.content)
                        if (categories.any { it.second == "heart_rate" }) {
                            respond("""{"metric_type":["You already have a heart_rate category"]}""", HttpStatusCode.BadRequest, jsonHeaders)
                        } else {
                            categories += 5 to "heart_rate"
                            respond("""{"id":5,"name":"Heart rate","unit":"bpm","metric_type":"heart_rate"}""", HttpStatusCode.Created, jsonHeaders)
                        }
                    }
                    else -> error("method")
                }
                "/api/v2/upload-powersync-data" -> {
                    assertEquals(HttpMethod.Put, req.method)
                    val body = Json.parseToJsonElement((req.body as TextContent).text).jsonObject
                    uploads += body
                    uploadAuth += req.headers["Authorization"]
                    val (status, text) = replies.removeFirstOrNull() ?: (HttpStatusCode.OK to """{"status": "ok!"}""")
                    if (status == HttpStatusCode.OK && text.contains("ok!")) {
                        val data = body["data"]!!.jsonObject
                        stored[data["external_id"]!!.jsonPrimitive.content] = data
                    }
                    respond(text, status, jsonHeaders)
                }
                else -> error("unexpected $path")
            }
        }

        fun uploadCount() = requests.count { it.second == "/api/v2/upload-powersync-data" }
    }

    private class Rig(val db: PowerSyncDatabase, val server: Server, val tokens: FakeTokens, val clock: MutableClock, val health: SyncHealth, val newSink: (Boolean) -> HrSink) {
        val sink = newSink(true)
        suspend fun rows() = db.getAll("SELECT id, session_id, kind, t, bpm, external_id, status FROM hr_buffer ORDER BY t") {
            mapOf("id" to it.getString("id"), "t" to it.getLong(3).toString(), "bpm" to it.getLong(4).toString(),
                "external_id" to it.getString("external_id"), "status" to it.getString("status"))
        }
        suspend fun refused() = kvGet(db, "hr_refused")?.toInt() ?: 0
    }

    private fun rig(withCategory: Boolean = true, test: suspend CoroutineScope.(Rig) -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val server = Server()
        if (withCategory) server.categories += 5 to "heart_rate"
        val tokens = FakeTokens("at-1", refreshTo = "at-2")
        val clock = MutableClock(t0.plus(1, ChronoUnit.HOURS))
        try {
            val health = SyncHealth(db, clock)
            test(Rig(db, server, tokens, clock, health) { enabled ->
                HrSink(db, HttpClient(server.engine), "https://wger.example", tokens, clock, enabled, device, health)
            })
        } finally {
            db.close()
        }
    }

    private fun s(sec: Long, bpm: Int) = HrSample(t0.plusSeconds(sec), bpm)

    @Test
    fun ensureCategoryCreatesOnceAndHandlesConflict() {
        rig(withCategory = false) { r ->
            assertEquals("5", r.sink.ensureCategory())
            assertEquals(listOf(HttpMethod.Get, HttpMethod.Post), r.server.requests.map { it.first })
            assertEquals("5", r.sink.ensureCategory())
            assertEquals("5", r.newSink(true).ensureCategory()) // cached in kv
            assertEquals(2, r.server.requests.size)
            assertEquals(1, r.server.categories.size)
        }
        rig(withCategory = true) { r ->
            r.server.hideCategoriesOnce = true // created elsewhere between our GET and POST
            assertEquals("5", r.sink.ensureCategory())
            assertEquals(listOf(HttpMethod.Get, HttpMethod.Post, HttpMethod.Get), r.server.requests.map { it.first })
            assertEquals(1, r.server.categories.size)
        }
        rig(withCategory = false) { r ->
            r.server.categories += 9 to "weight" // a filter the server ignored still never picks another type
            r.server.categories += 5 to "heart_rate"
            assertEquals("5", r.sink.ensureCategory())
        }
    }

    @Test
    fun bufferMintsExternalIdPerStoredSample() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 125))
        r.sink.buffer("sess-1", "workout", s(10, 130))
        val before = r.rows()
        r.sink.buffer("sess-1", "workout", s(5, 125)) // the same (session, kind, t) again
        r.newSink(true).buffer("sess-1", "workout", s(10, 131))
        val rows = r.rows()
        assertEquals(3, rows.size)
        assertEquals(before, rows)
        val ids = rows.map { it.getValue("external_id") }
        assertEquals(3, ids.toSet().size)
        rows.forEach { row ->
            val ext = row.getValue("external_id")
            assertTrue(ext, uuid7Re.matches(ext))
            // uuid7(t): the 48-bit timestamp is the sample instant
            assertEquals(row.getValue("t").toLong(), ext.replace("-", "").substring(0, 12).toLong(16))
            assertEquals("pending", row.getValue("status"))
        }
        // A different kind or session at the same instant is a different stored sample.
        r.sink.buffer(null, "talk_test", s(0, 120))
        assertEquals(4, r.rows().size)
        // Invalid samples are dropped.
        r.sink.buffer("sess-1", "workout", s(20, 0))
        r.sink.buffer("sess-1", "workout", s(25, 260))
        assertEquals(4, r.rows().size)
        assertTrue(runCatching { r.sink.buffer("sess-1", "recording", s(30, 100)) }.isFailure)
    }

    @Test
    fun uploadWritesDeviceRowsWithStoredExternalIds() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer(null, "talk_test", s(1, 99))
        val stored = r.rows()
        assertEquals(2, r.sink.upload())
        assertEquals(2, r.server.uploads.size)
        r.server.uploads.zip(stored).forEachIndexed { i, (body, row) ->
            assertEquals("measurements_measurement", body["table"]!!.jsonPrimitive.content)
            assertEquals("PUT", body["op"]!!.jsonPrimitive.content)
            val data = body["data"]!!.jsonObject
            assertEquals(row.getValue("id"), body["id"]!!.jsonPrimitive.content)
            assertEquals(row.getValue("id"), data["id"]!!.jsonPrimitive.content)
            assertEquals(5, data["category"]!!.jsonPrimitive.int)
            assertEquals("device", data["source"]!!.jsonPrimitive.content)
            assertEquals(row.getValue("external_id"), data["external_id"]!!.jsonPrimitive.content)
            assertEquals(row.getValue("bpm").toInt(), data["value"]!!.jsonPrimitive.int)
            assertEquals(Instant.ofEpochMilli(row.getValue("t").toLong()).toString(), data["date"]!!.jsonPrimitive.content)
            val expectedExtra = if (i == 0) HrContract.extraData("Google", "Pixel Watch 3", "wger-wear/0.1.0", "workout", "sess-1")
            else HrContract.extraData("Google", "Pixel Watch 3", "wger-wear/0.1.0", "talk_test", null)
            assertEquals(expectedExtra, data["extra_data"]!!.jsonPrimitive.content)
        }
        assertEquals(listOf("Bearer at-1", "Bearer at-1"), r.server.uploadAuth)
        assertEquals(emptyList<Any>(), r.rows())
        assertEquals(0, r.refused())
    }

    @Test
    fun workoutBufferedAt5s() = rig { r ->
        val buf = BucketBuffer(bucketFor("workout"))
        for (sec in 0L until 14L) buf.add(s(sec, 100 + sec.toInt()))?.let { r.sink.buffer("sess-1", "workout", it) }
        buf.flush()?.let { r.sink.buffer("sess-1", "workout", it) }
        assertEquals(listOf(t0, t0.plusSeconds(5), t0.plusSeconds(10)).map { it.toEpochMilli().toString() }, r.rows().map { it.getValue("t") })
        assertEquals(listOf("102", "107", "112"), r.rows().map { it.getValue("bpm") }) // 10,11,12,13 -> 111.5 -> 112
    }

    @Test
    fun talkTestBufferedAt1s() = rig { r ->
        val buf = BucketBuffer(bucketFor("talk_test"))
        for (half in 0L until 20L) {
            val sample = HrSample(t0.plusMillis(500 * half), 110 + (half % 3).toInt())
            buf.add(sample)?.let { r.sink.buffer(null, "talk_test", it) }
        }
        buf.flush()?.let { r.sink.buffer(null, "talk_test", it) }
        val rows = r.rows()
        assertEquals(10, rows.size)
        assertEquals((0L until 10L).map { t0.plusSeconds(it).toEpochMilli().toString() }, rows.map { it.getValue("t") })
        r.sink.record(null, "talk_test")
        assertEquals(10, r.server.uploads.size)
        assertEquals(emptyList<Any>(), r.rows())
    }

    @Test
    fun reuploadAfterCrashDoesNotDuplicate() = rig { r ->
        listOf(s(0, 120), s(5, 121), s(10, 122)).forEach { r.sink.buffer("sess-1", "workout", it) }
        val before = r.rows().map { it.getValue("external_id") }
        r.server.replies += HttpStatusCode.OK to okBody
        r.server.replies += HttpStatusCode.ServiceUnavailable to """{"error":"Temporarily unavailable"}"""
        assertEquals(1, r.sink.upload()) // the second request fails; the process then dies
        val restarted = r.newSink(true)
        assertEquals(2, restarted.upload())
        val sent = r.server.uploads.map { it["data"]!!.jsonObject["external_id"]!!.jsonPrimitive.content }
        assertEquals(before, sent.distinct())
        assertEquals(before.toSet(), r.server.stored.keys)
        assertEquals(emptyList<Any>(), r.rows())
    }

    @Test
    fun duplicateExternalIdCountsAsAccepted() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.server.replies += HttpStatusCode.OK to duplicateBody
        assertEquals(1, r.sink.upload())
        assertEquals(emptyList<Any>(), r.rows())
        assertEquals(0, r.refused())
    }

    @Test
    fun refusedUploadParkedNotRetried() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        r.sink.buffer("sess-1", "workout", s(10, 122))
        r.server.replies += HttpStatusCode.OK to deviceRefusedBody // stock wger without the device source
        r.server.replies += HttpStatusCode.OK to """{"error": "Validation failed", "details": {"value": ["bad request"]}}"""
        r.server.replies += HttpStatusCode.OK to okBody
        assertEquals(1, r.sink.upload())
        assertEquals(listOf("refused", "refused"), r.rows().map { it.getValue("status") })
        assertEquals(2, r.refused())
        assertEquals(3, r.server.uploadCount())
        assertEquals(0, r.sink.upload())
        assertEquals(0, r.newSink(true).upload())
        assertEquals("parked rows are never sent again", 3, r.server.uploadCount())
        assertEquals(2, r.refused())
    }

    @Test
    fun refusedHrNeverBlocksLogs() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val logTables = mutableListOf<String>()
        val engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/api/v2/measurement-category/" ->
                    respond("""{"results":[{"id":5,"metric_type":"heart_rate"}]}""", HttpStatusCode.OK, jsonHeaders)
                "/api/v2/upload-powersync-data" -> {
                    val table = Json.parseToJsonElement((req.body as TextContent).text).jsonObject["table"]!!.jsonPrimitive.content
                    if (table == "measurements_measurement") {
                        respond(deviceRefusedBody, HttpStatusCode.OK, jsonHeaders)
                    } else {
                        logTables += table
                        respond(okBody, HttpStatusCode.OK, jsonHeaders)
                    }
                }
                else -> error("unexpected ${req.url}")
            }
        }
        val http = HttpClient(engine)
        val tokens = FakeTokens()
        val store = GymStore(db, MutableClock(t0), ZoneId.of("America/New_York"))
        val day = DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push", false, "", listOf(entry(id = 300, exerciseId = 73)))
        val sid = store.startOrJoin(day, t0)
        val sink = HrSink(db, http, "https://wger.example", tokens, MutableClock(t0), true, device)
        sink.buffer(sid, "workout", s(0, 120))
        store.logSet(sid, day, day.entries.single(), 8.0, 1, 60.0, 1, 2.0, t0.plusSeconds(60))
        sink.buffer(sid, "workout", s(5, 121))

        // HR never enters the PowerSync CRUD queue.
        val crudTables = db.getAll("SELECT data FROM ps_crud") { Json.parseToJsonElement(it.getString(0)!!).jsonObject["type"]!!.jsonPrimitive.content }
        assertEquals(listOf("manager_workoutsession", "manager_workoutlog"), crudTables)

        assertEquals(0, sink.upload())
        assertEquals(2, kvGet(db, "hr_refused")!!.toInt())
        val connector = WgerConnector(http, "https://wger.example", tokens, onRejected = {})
        repeat(2) { connector.uploadData(db) }
        assertEquals(listOf("manager_workoutsession", "manager_workoutlog"), logTables)
        assertNull("log queue drained", db.getNextCrudTransaction())
        db.close()
    }

    @Test
    fun unauthorizedOnceRefreshesAndRetries() = rig { r ->
        r.sink.ensureCategory()
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.server.replies += HttpStatusCode.Unauthorized to ""
        assertEquals(1, r.sink.upload())
        assertEquals(1, r.tokens.refreshes)
        assertEquals(0, r.tokens.signIns)
        assertEquals(listOf("Bearer at-1", "Bearer at-2"), r.server.uploadAuth)
        assertEquals(emptyList<Any>(), r.rows())
    }

    @Test
    fun unauthorizedTwiceParksQueueAndNeedsSignIn() = rig { r ->
        r.sink.ensureCategory()
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        r.server.replies += HttpStatusCode.Unauthorized to ""
        r.server.replies += HttpStatusCode.Unauthorized to ""
        assertEquals(0, r.sink.upload())
        assertEquals(1, r.tokens.signIns)
        assertEquals(2, r.server.uploadCount())
        assertEquals(listOf("pending", "pending"), r.rows().map { it.getValue("status") })
        assertEquals(0, r.refused())
        // Paused until get() hands out a token other than the refused one.
        assertEquals(0, r.sink.upload())
        assertEquals(2, r.server.uploadCount())
        assertEquals(1, r.tokens.signIns)
        r.tokens.token = "at-after-sign-in"
        assertEquals(2, r.sink.upload())
        assertEquals(listOf("Bearer at-after-sign-in", "Bearer at-after-sign-in"), r.server.uploadAuth.drop(2))
    }

    @Test
    fun serverErrorKeepsRowPending() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        r.server.replies += HttpStatusCode.ServiceUnavailable to """{"error":"Temporarily unavailable"}"""
        assertEquals(0, r.sink.upload())
        assertEquals(1, r.server.uploadCount()) // stops at the first 5xx
        assertEquals(listOf("pending", "pending"), r.rows().map { it.getValue("status") })
        assertEquals(0, r.refused())
        assertEquals(2, r.sink.upload()) // retried on the next upload
    }

    @Test
    fun networkErrorKeepsRowPending() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val sink = HrSink(db, HttpClient(MockEngine { throw java.io.IOException("offline") }), "https://wger.example",
            FakeTokens(), MutableClock(t0), true, device)
        sink.buffer("sess-1", "workout", s(0, 120))
        assertEquals(0, sink.upload())
        assertEquals(1L, db.get("SELECT count(*) FROM hr_buffer WHERE status = 'pending'") { it.getLong(0)!! })
        db.close()
    }

    @Test
    fun disabledKeepsBufferAndWritesNothing() = rig { r ->
        val off = r.newSink(false)
        off.buffer("sess-1", "workout", s(0, 120))
        off.buffer("sess-1", "workout", s(5, 121))
        assertEquals(0, off.upload())
        assertEquals(0, off.record("sess-1", "workout"))
        assertEquals(emptyList<Any>(), r.server.requests)
        assertEquals(2, r.rows().size)
    }

    @Test
    /** W-13 (B-M8): with the sink enabled too, nothing older than 30 days stays on the watch, pending or parked. */
    fun purgeDropsPendingRowsOlderThan30DaysEvenWhileEnabled() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        r.server.replies += HttpStatusCode.OK to deviceRefusedBody // parks the first row
        r.server.replies += HttpStatusCode.ServiceUnavailable to "{}" // the second stays pending (paused)
        r.sink.upload()
        assertEquals(listOf("refused", "pending"), r.rows().map { it.getValue("status") })
        r.clock.now = t0.plus(30, ChronoUnit.DAYS)
        assertEquals(0, r.sink.purge())
        r.sink.buffer("sess-2", "workout", HrSample(r.clock.now, 122))
        r.clock.now = t0.plus(30, ChronoUnit.DAYS).plusSeconds(6)
        assertEquals("the parked and the pending row, both over 30 days old", 2, r.sink.purge())
        assertEquals(listOf("pending"), r.rows().map { it.getValue("status") })
        assertEquals("the newer pending row stays", t0.plus(30, ChronoUnit.DAYS).toEpochMilli().toString(), r.rows().single().getValue("t"))
    }

    /** W-17 (C-M3): one run sends at most [maxRows] rows; the rest stay pending, oldest first, for the next run. */
    @Test
    fun uploadIsBoundedPerRun() = rig { r ->
        for (i in 0 until 5) r.sink.buffer("sess-1", "workout", s(i * 5L, 120 + i))
        assertEquals(2, r.sink.upload(maxRows = 2))
        assertEquals(2, r.server.uploadCount())
        assertEquals(listOf(s(10, 0).t, s(15, 0).t, s(20, 0).t).map { it.toEpochMilli().toString() }, r.rows().map { it.getValue("t") })
        assertEquals(3, r.sink.upload())
        assertEquals(5, r.server.uploadCount())
        assertEquals(0, r.rows().size)
    }

    @Test
    fun purgeDropsOldRowsWhenDisabled() = rig { r ->
        val off = r.newSink(false)
        off.buffer("sess-1", "workout", s(0, 120))
        r.clock.now = t0.plus(30, ChronoUnit.DAYS)
        off.buffer("sess-2", "workout", HrSample(r.clock.now, 121))
        assertEquals(0, off.purge())
        assertEquals(2, r.rows().size)
        r.clock.now = t0.plus(30, ChronoUnit.DAYS).plusSeconds(1)
        assertEquals(1, off.purge())
        assertEquals(1, r.rows().size)
        assertNotEquals(t0.toEpochMilli().toString(), r.rows().single().getValue("t"))
    }

    @Test
    fun forbiddenKeepsRowsPendingNotParked() = rig { r ->
        r.sink.ensureCategory()
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        // T7-403: 403 is an auth failure (refresh once, then sign in), never a refusal.
        r.server.replies += HttpStatusCode.Forbidden to ""
        r.server.replies += HttpStatusCode.Forbidden to ""
        assertEquals(0, r.sink.upload())
        assertEquals(1, r.tokens.refreshes)
        assertEquals(1, r.tokens.signIns)
        assertEquals(2, r.server.uploadCount())
        assertEquals(listOf("pending", "pending"), r.rows().map { it.getValue("status") })
        assertEquals(0, r.refused())
        assertEquals(0, r.sink.upload()) // paused: same refused token
        assertEquals(2, r.server.uploadCount())
        r.tokens.token = "at-after-sign-in"
        assertEquals(2, r.sink.upload())
    }

    @Test
    fun forbiddenOnceRefreshesAndRetries() = rig { r ->
        r.sink.ensureCategory()
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.server.replies += HttpStatusCode.Forbidden to ""
        assertEquals(1, r.sink.upload())
        assertEquals(1, r.tokens.refreshes)
        assertEquals(0, r.tokens.signIns)
        assertEquals(listOf("Bearer at-1", "Bearer at-2"), r.server.uploadAuth)
    }

    @Test
    fun transientClientErrorsKeepRowsPending() = rig { r ->
        r.sink.ensureCategory()
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        for ((i, code) in listOf(408, 409, 425, 429).withIndex()) {
            r.server.replies += HttpStatusCode.fromValue(code) to """{"detail":"try later"}"""
            assertEquals("$code", 0, r.sink.upload())
            assertEquals("$code stops at the first row", i + 1, r.server.uploadCount())
            assertEquals(listOf("pending", "pending"), r.rows().map { it.getValue("status") })
            assertEquals(0, r.refused())
        }
        assertEquals(2, r.sink.upload())
    }

    @Test
    fun staleCategoryIsReResolved() = rig { r ->
        assertEquals("5", r.sink.ensureCategory())
        r.sink.buffer("sess-1", "workout", s(0, 120))
        // The user deleted and recreated the heart_rate category in wger.
        r.server.categories.clear()
        r.server.categories += 7 to "heart_rate"
        r.server.replies += HttpStatusCode.OK to
            """{"error": "Validation failed", "details": {"category": ["Invalid pk \"5\" - object does not exist."]}}"""
        assertEquals(0, r.sink.upload())
        assertEquals(listOf("pending"), r.rows().map { it.getValue("status") })
        assertEquals(0, r.refused())
        assertNull(kvGet(r.db, HrSink.KV_CATEGORY))
        assertEquals(1, r.sink.upload())
        assertEquals(7, r.server.uploads.last()["data"]!!.jsonObject["category"]!!.jsonPrimitive.int)
        assertEquals("7", kvGet(r.db, HrSink.KV_CATEGORY))
    }

    @Test
    fun nonJsonSuccessBodyKeepsRowPending() = rig { r ->
        r.sink.ensureCategory()
        r.sink.buffer("sess-1", "workout", s(0, 120))
        for (body in listOf("<html>proxy login</html>", "", "[]", "\"ok\"")) {
            r.server.replies += HttpStatusCode.OK to body
            assertEquals(body, 0, r.sink.upload())
            assertEquals(listOf("pending"), r.rows().map { it.getValue("status") })
        }
        assertEquals(0, r.refused())
        assertEquals(1, r.sink.upload())
    }

    // --- sync problems (Task 2) ---

    private val categoryOk = """{"count":1,"results":[{"id":5,"name":"Heart rate","unit":"bpm","metric_type":"heart_rate"}]}"""

    /** A sink over [handler] (the category and upload endpoints) with its own health record. */
    private fun <T> withSink(
        handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData,
        test: suspend (HrSink, SyncHealth, PowerSyncDatabase) -> T,
    ): T = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        try {
            val clock = MutableClock(t0)
            val health = SyncHealth(db, clock)
            test(HrSink(db, HttpClient(MockEngine(handler)), "https://wger.example", FakeTokens(), clock, true, device, health), health, db)
        } finally {
            db.close()
        }
    }

    private fun isCategory(req: io.ktor.client.request.HttpRequestData) = req.url.encodedPath == "/api/v2/measurement-category/"

    @Test
    fun anUnreachableServerKeepsRowsAndRecordsTheProblem() = withSink({ throw java.io.IOException("offline") }) { sink, health, _ ->
        sink.buffer("sess-1", "workout", s(0, 120))
        assertEquals(0, sink.upload())
        assertEquals(1L, sink.pendingCount())
        assertEquals(SyncProblem.UNREACHABLE, health.current(SyncQueue.HR))
        assertNull(health.current(SyncQueue.CRUD))
    }

    @Test
    fun aCategoryServerErrorIsServerErrorNotUnreachable() = withSink({ respond("", HttpStatusCode.InternalServerError) }) { sink, health, _ ->
        val e = runCatching { sink.ensureCategory() }.exceptionOrNull()
        assertTrue("$e", e is UploadHttpException && e.status == 500)
        assertEquals(SyncProblem.SERVER_ERROR, health.current(SyncQueue.HR))
    }

    @Test
    fun aCategoryLoginPageIsBadAnswer() = withSink({ respond("<html>", HttpStatusCode.OK, headersOf("Content-Type", "text/html")) }) { sink, health, _ ->
        sink.buffer("sess-1", "workout", s(0, 120))
        assertTrue(runCatching { sink.ensureCategory() }.exceptionOrNull() is NotJsonAnswerException)
        assertEquals(SyncProblem.BAD_ANSWER, health.current(SyncQueue.HR))
        health.succeeded(SyncQueue.HR)
        assertEquals(0, sink.upload())
        assertEquals(SyncProblem.BAD_ANSWER, health.current(SyncQueue.HR))
        assertEquals(1L, sink.pendingCount())
    }

    @Test
    fun anOversizeCategoryAnswerIsBadAnswer() {
        val big = "{\"results\":[\"" + "x".repeat(1 shl 20) + "\"]}"
        withSink({ respond(big, HttpStatusCode.OK, jsonHeaders) }) { sink, health, _ ->
            sink.buffer("sess-1", "workout", s(0, 120))
            assertTrue(runCatching { sink.ensureCategory() }.exceptionOrNull() is NotJsonAnswerException)
            assertEquals(SyncProblem.BAD_ANSWER, health.current(SyncQueue.HR))
            assertEquals(0, sink.upload())
            assertEquals(1L, sink.pendingCount())
        }
    }

    @Test
    fun anEndlessCategoryAnswerIsBadAnswer() {
        val body = EndlessBody()
        withSink({ respond(body, HttpStatusCode.OK, jsonHeaders) }) { sink, health, _ ->
            val e = kotlinx.coroutines.withTimeout(5_000) { runCatching { sink.ensureCategory() }.exceptionOrNull() }
            assertTrue("$e", e is NotJsonAnswerException)
            assertEquals(SyncProblem.BAD_ANSWER, health.current(SyncQueue.HR))
        }
    }

    @Test
    fun aCategoryConflictWithNoneFoundIsServerError() = withSink({ req ->
        when (req.method) {
            HttpMethod.Get -> respond("""{"count":0,"results":[]}""", HttpStatusCode.OK, jsonHeaders)
            else -> respond("""{"metric_type":["exists"]}""", HttpStatusCode.BadRequest, jsonHeaders)
        }
    }) { sink, health, _ ->
        val e = runCatching { sink.ensureCategory() }.exceptionOrNull()
        assertTrue("$e", e is UploadHttpException && e.status == 400)
        assertEquals(SyncProblem.SERVER_ERROR, health.current(SyncQueue.HR))
    }

    @Test
    fun anAcceptedRowClearsOnlyTheHrProblem() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.health.failed(SyncQueue.CRUD, SyncProblem.UNREACHABLE)
        r.health.failed(SyncQueue.HR, SyncProblem.SERVER_ERROR)
        assertEquals(1, r.sink.upload())
        assertNull(r.health.current(SyncQueue.HR))
        assertEquals(SyncProblem.UNREACHABLE, r.health.current(SyncQueue.CRUD))
    }

    @Test
    fun aNotFoundKeepsHrRowsPending() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        for (code in listOf(HttpStatusCode.NotFound, HttpStatusCode.MethodNotAllowed)) {
            r.server.replies += code to """{"error":"x"}"""
            assertEquals(0, r.sink.upload())
            assertEquals(2L, r.sink.pendingCount())
            assertEquals(SyncProblem.SERVER_ERROR, r.health.current(SyncQueue.HR))
            r.health.succeeded(SyncQueue.HR)
        }
        assertEquals(0, r.refused())
        assertTrue(r.rows().none { it["status"] == "refused" })
    }

    @Test
    fun aClientErrorStatusKeepsHrRowsPending() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        for (code in listOf(410, 413, 422)) {
            r.server.replies += HttpStatusCode.fromValue(code) to """{"error":"x"}"""
            assertEquals(0, r.sink.upload())
            assertEquals("$code", 1L, r.sink.pendingCount())
            assertEquals(SyncProblem.SERVER_ERROR, r.health.current(SyncQueue.HR))
            r.health.succeeded(SyncQueue.HR)
        }
        assertEquals(0, r.refused())
        assertTrue(r.rows().none { it["status"] == "refused" })
    }

    @Test
    fun aBadRequestKeepsHrRowsPending() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        repeat(2) { r.server.replies += HttpStatusCode.BadRequest to """{"detail":"bad request"}""" }
        assertEquals(0, r.sink.upload())
        assertEquals(2L, r.sink.pendingCount())
        assertEquals(0, r.refused())
        assertTrue(r.rows().none { it["status"] == "refused" })
        assertEquals(SyncProblem.SERVER_ERROR, r.health.current(SyncQueue.HR))
        assertNull(r.health.current(SyncQueue.CRUD))
    }

    @Test
    fun aPurgedPendingRowIsCounted() = rig { r ->
        r.sink.buffer("sess-1", "workout", s(0, 120))
        r.sink.buffer("sess-1", "workout", s(5, 121))
        r.sink.buffer("sess-1", "workout", s(10, 122))
        r.db.execute("UPDATE hr_buffer SET status = 'refused' WHERE bpm = 122")
        kvSet(r.db, HrSink.KV_REFUSED, "1")
        r.clock.now = t0.plus(31, ChronoUnit.DAYS)
        assertEquals(3, r.sink.purge())
        assertEquals("2", kvGet(r.db, HrSink.KV_EXPIRED))
        assertEquals(r.clock.now.toEpochMilli().toString(), kvGet(r.db, HrSink.KV_EXPIRED_AT))
        assertEquals("1", kvGet(r.db, HrSink.KV_REFUSED))
        assertEquals(0, r.sink.purge())
        assertEquals("2", kvGet(r.db, HrSink.KV_EXPIRED))
        // Nothing dropped while the notice is current: no kv row is written.
        r.db.execute("DELETE FROM kv WHERE id = ?", listOf(HrSink.KV_EXPIRED_AT))
        kvSet(r.db, HrSink.KV_EXPIRED_AT, r.clock.now.toEpochMilli().toString())
        val before = r.db.getAll("SELECT id, value FROM kv ORDER BY id") { it.getString(0) + "=" + it.getString(1) }
        assertEquals(0, r.sink.purge())
        assertEquals(before, r.db.getAll("SELECT id, value FROM kv ORDER BY id") { it.getString(0) + "=" + it.getString(1) })
    }

    @Test
    fun anExpiryWindowRestartsAndClears() = rig { r ->
        suspend fun expireOne(at: Instant, row: Int) {
            r.sink.buffer("sess-$row", "workout", HrSample(at.minus(31, ChronoUnit.DAYS), 120))
            r.clock.now = at
            assertEquals(1, r.sink.purge())
        }
        expireOne(t0, 1)
        assertEquals("1", kvGet(r.db, HrSink.KV_EXPIRED))
        expireOne(t0, 4)
        assertEquals("2", kvGet(r.db, HrSink.KV_EXPIRED))
        expireOne(t0.plus(10, ChronoUnit.DAYS), 2)
        assertEquals("3", kvGet(r.db, HrSink.KV_EXPIRED))
        assertEquals(t0.plus(10, ChronoUnit.DAYS).toEpochMilli().toString(), kvGet(r.db, HrSink.KV_EXPIRED_AT))
        r.clock.now = t0.plus(41, ChronoUnit.DAYS)
        assertEquals(0, r.sink.purge())
        assertNull(kvGet(r.db, HrSink.KV_EXPIRED))
        assertNull(kvGet(r.db, HrSink.KV_EXPIRED_AT))
        expireOne(t0.plus(50, ChronoUnit.DAYS), 3)
        assertEquals("1", kvGet(r.db, HrSink.KV_EXPIRED))
    }

    /** Task 6: the Finish-time upload sends at most `maxRows` rows; the hold sends the rest. */
    @Test
    fun theFinishUploadIsBoundedByRows() = rig { r ->
        val hr = SessionHr(r.sink, AccountGate(), 0L, Mutex()).apply { attach("sess-1") }
        for (i in 0 until 400) r.sink.buffer("sess-1", "workout", s(i * 5L, 120))
        assertEquals(300, hr.finish(maxRows = 300))
        assertEquals(100L, r.sink.pendingCount())
    }

    /** Task 6: the Finish-time upload is bounded in time, the wait for the sync lock included. */
    @Test
    fun theFinishUploadIsBoundedByTime() {
        withSink({ awaitCancellation() }) { sink, _, _ ->
            val hr = SessionHr(sink, AccountGate(), 0L, Mutex()).apply { attach("sess-1") }
            sink.buffer("sess-1", "workout", s(0, 120))
            val began = System.nanoTime()
            assertEquals("an answer that never comes", 0, withTimeout(5_000) { hr.finish(limitMs = 100) })
            assertTrue("returned within 1 s", System.nanoTime() - began < 1_000_000_000L)
            assertEquals(1L, sink.pendingCount())
        }
        rig { r ->
            val lock = Mutex()
            val hr = SessionHr(r.sink, AccountGate(), 0L, lock).apply { attach("sess-1") }
            r.sink.buffer("sess-1", "workout", s(0, 120))
            lock.lock()
            try {
                val began = System.nanoTime()
                assertEquals("the sync lock is held elsewhere", 0, withTimeout(5_000) { hr.finish(limitMs = 100) })
                assertTrue("returned within 1 s", System.nanoTime() - began < 1_000_000_000L)
            } finally {
                lock.unlock()
            }
            assertEquals(1L, r.sink.pendingCount())
            assertEquals(0, r.server.uploadCount())
        }
    }
}
