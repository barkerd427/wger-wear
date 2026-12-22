package io.github.barkerd427.wgerwear.core.sync

import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.PowerSyncDatabase
import com.powersync.db.getDoubleOptional
import com.powersync.db.getLongOptional
import com.powersync.db.getString
import com.powersync.db.getStringOptional
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import com.powersync.sync.configureSyncHttpClient
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A fake wger + PowerSync service for two real (in-memory) PowerSync clients.
 *
 * - REST: `/api/v2/powersync-token` and `/api/v2/upload-powersync-data`, which applies each upload to
 *   [rows] the way wger's handlers do (Django FK names `session` -> column `session_id`).
 * - Sync: `POST /ps/sync/stream` answers with the whole server state as one checkpoint in a fresh
 *   bucket and ends the response; the client reconnects after its retry delay and gets the next
 *   snapshot. `write-checkpoint2.json` returns the upload counter, and every checkpoint carries it, so a
 *   client applies downloads only after its own uploads are acknowledged, as with the real service.
 *
 * This is the PowerSync protocol the Rust sync client speaks (ndjson lines `checkpoint`, `data`,
 * `checkpoint_complete`), not a shortcut into the local tables. Task 13 covers the real service.
 */
class FakeWger {
    val rows = linkedMapOf<String, LinkedHashMap<String, JsonObject>>()
    val uploads = mutableListOf<JsonObject>()
    val syncRequests = mutableListOf<JsonObject>()
    private var writeCheckpoint = 0L
    private var opId = 0L
    private var snapshot = 0

    private val fkColumns = setOf("routine", "day", "session", "exercise", "slot_entry", "repetitions_unit", "weight_unit")

    val engine = MockEngine { req -> synchronized(this@FakeWger) { handle(req) } }

    /** Client for REST calls (the connector). */
    val rest = HttpClient(engine)

    /** Client for the sync stream; PowerSync needs its plugins on an injected client. */
    @OptIn(ExperimentalPowerSyncAPI::class)
    val sync = HttpClient(engine) { configureSyncHttpClient() }

    fun table(name: String): Map<String, JsonObject> = synchronized(this) { rows[name]?.toMap() ?: emptyMap() }

    private fun MockRequestHandleScope.handle(req: HttpRequestData) = when (req.url.encodedPath) {
        "/api/v2/powersync-token" ->
            respond("""{"token":"ps-jwt","powersync_url":"https://wger.example/ps"}""", HttpStatusCode.OK, jsonHeaders)
        "/api/v2/upload-powersync-data" -> {
            val body = Json.parseToJsonElement((req.body as TextContent).text).jsonObject
            uploads += body
            apply(req.method, body)
            writeCheckpoint++
            respond("""{"status":"ok!"}""", HttpStatusCode.OK, jsonHeaders)
        }
        "/ps/write-checkpoint2.json" ->
            respond("""{"data":{"write_checkpoint":"$writeCheckpoint"}}""", HttpStatusCode.OK, jsonHeaders)
        "/ps/sync/stream" -> {
            syncRequests += Json.parseToJsonElement((req.body as TextContent).text).jsonObject
            respond(snapshotLines(), HttpStatusCode.OK, headersOf("Content-Type", "application/x-ndjson"))
        }
        else -> error("FakeWger: unexpected ${req.method.value} ${req.url}")
    }

    private fun apply(method: HttpMethod, body: JsonObject) {
        val table = body.getValue("table").jsonPrimitive.content
        val data = body.getValue("data").jsonObject
        val id = data.getValue("id").jsonPrimitive.content
        val columns = data.filterKeys { it != "id" }.mapKeys { (k, _) -> if (k in fkColumns) "${k}_id" else k }
        val t = rows.getOrPut(table) { linkedMapOf() }
        when (method) {
            HttpMethod.Put -> t[id] = JsonObject(columns)
            HttpMethod.Patch -> t[id] = JsonObject((t[id] ?: JsonObject(emptyMap())) + columns)
            HttpMethod.Delete -> t.remove(id)
            else -> error("method $method")
        }
    }

    private fun snapshotLines(): String {
        val bucket = "snap${++snapshot}"
        val ops = rows.flatMap { (table, byId) ->
            byId.map { (id, cols) ->
                buildJsonObject {
                    put("op_id", (++opId).toString())
                    put("op", "PUT")
                    put("object_type", table)
                    put("object_id", id)
                    put("checksum", 1)
                    put("data", JsonObject(cols + ("id" to JsonPrimitive(id))).toString())
                    put("subkey", null as String?)
                }
            }
        }
        val last = (++opId).toString()
        val checkpoint = buildJsonObject {
            put(
                "checkpoint",
                buildJsonObject {
                    put("last_op_id", last)
                    put("write_checkpoint", writeCheckpoint.toString())
                    put(
                        "buckets",
                        buildJsonArray {
                            add(buildJsonObject { put("bucket", bucket); put("checksum", ops.size); put("priority", 3); put("count", ops.size) })
                        },
                    )
                },
            )
        }
        val data = buildJsonObject {
            put(
                "data",
                buildJsonObject {
                    put("bucket", bucket)
                    put("data", buildJsonArray { ops.forEach { add(it) } })
                    put("has_more", false)
                    put("after", null as String?)
                    put("next_after", last)
                },
            )
        }
        val complete = buildJsonObject { put("checkpoint_complete", buildJsonObject { put("last_op_id", last) }) }
        return listOf(checkpoint, data, complete).joinToString("\n", postfix = "\n")
    }
}

/** Connects a client to [FakeWger] with short retry delays (the stream ends after each snapshot). */
suspend fun PowerSyncDatabase.connectFake(fake: FakeWger, connector: WgerConnector, watch: Boolean) {
    if (watch) {
        connectWatch(this, connector, syncClient = fake.sync, crudThrottleMs = 10, retryDelayMs = 50)
    } else {
        // The phone (Flutter) subscribes to the default streams.
        connect(connector, crudThrottleMs = 10, retryDelayMs = 50,
            options = SyncOptions(clientConfiguration = SyncClientConfiguration.ExistingClient(fake.sync)))
    }
}

/**
 * The stock wger Flutter app on the phone, reduced to the rows it writes: sessions and logs with
 * untagged UUIDv7 ids, datetimes as millisecond UTC ISO strings, the gym-mode session rule copied
 * from wger-project/flutter 2.1.1 `workout_logs_repository._sessionIdFor` (open and started <= 5 h ago,
 * else a new session with `day_id`; an ended session is never reused).
 */
class Phone(val db: PowerSyncDatabase, private val zone: ZoneId) {
    private fun iso(i: Instant) = i.toString().removeSuffix("Z").let { if ('.' in it) it else "$it.000" } + "Z"

    suspend fun gymSession(routineId: Long, dayId: Long, now: Instant): String {
        val ours = db.getAll(
            "SELECT id, datetime_start, datetime_end FROM manager_workoutsession WHERE routine_id = ?",
            listOf(routineId),
        ) { Triple(it.getString("id"), it.getStringOptional("datetime_start")?.let(::parseInstant), it.getStringOptional("datetime_end")) }
        // Flutter 2.1.1 `workout_logs_repository._sessionIdFor` for a set logged now: an open session
        // started at most 5 h ago (an ended session is never reused)
        val found = ours.filter { (_, start, end) ->
            end == null && start != null && Duration.between(start, now) <= Duration.ofHours(5)
        }.maxByOrNull { it.second!! }
        if (found != null) return found.first
        val id = uuid7(now.toEpochMilli())
        db.execute(
            "INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, notes, datetime_start, date) " +
                "VALUES (?, ?, ?, '2', '', ?, ?)",
            listOf(id, routineId, dayId, iso(now), now.atZone(zone).toLocalDate().toString()),
        )
        return id
    }

    suspend fun logSet(
        sessionId: String, routineId: Long, slotEntryId: Long, exerciseId: Long, iteration: Int,
        reps: Double, weight: Double, at: Instant,
    ): String {
        val id = uuid7(at.toEpochMilli())
        db.execute(
            "INSERT INTO manager_workoutlog (id, session_id, routine_id, slot_entry_id, exercise_id, iteration, " +
                "repetitions, repetitions_unit_id, weight, weight_unit_id, date) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, 1, ?)",
            listOf(id, sessionId, routineId, slotEntryId, exerciseId, iteration, reps, weight, iso(at)),
        )
        return id
    }

    suspend fun endSession(sessionId: String, end: Instant) {
        db.execute("UPDATE manager_workoutsession SET datetime_end = ? WHERE id = ?", listOf(iso(end), sessionId))
    }

    suspend fun logs(sessionId: String): List<LogRow> = db.getAll(
        "SELECT id, slot_entry_id, exercise_id, repetitions, weight, rir, date FROM manager_workoutlog WHERE session_id = ? ORDER BY date, id",
        listOf(sessionId),
    ) {
        LogRow(it.getString("id"), it.getLongOptional("slot_entry_id"), it.getLongOptional("exercise_id") ?: 0,
            it.getDoubleOptional("repetitions"), it.getDoubleOptional("weight"), it.getDoubleOptional("rir"),
            parseInstant(it.getString("date"))!!)
    }

    suspend fun session(id: String): Map<String, String?>? = db.getOptional(
        "SELECT datetime_start, datetime_end FROM manager_workoutsession WHERE id = ?", listOf(id),
    ) { mapOf("start" to it.getStringOptional("datetime_start"), "end" to it.getStringOptional("datetime_end")) }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content
