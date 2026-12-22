package io.github.barkerd427.wgerwear.core.hr

import com.powersync.PowerSyncDatabase
import com.powersync.db.getLong
import com.powersync.db.internal.ConnectionContext
import com.powersync.db.getString
import com.powersync.db.getStringOptional
import io.github.barkerd427.wgerwear.core.sync.AccessTokens
import io.github.barkerd427.wgerwear.core.sync.Answer
import io.github.barkerd427.wgerwear.core.sync.NotJsonAnswerException
import io.github.barkerd427.wgerwear.core.sync.SignInRequiredException
import io.github.barkerd427.wgerwear.core.sync.SyncHealth
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.SyncQueue
import io.github.barkerd427.wgerwear.core.sync.TokenGate
import io.github.barkerd427.wgerwear.core.sync.UploadHttpException
import io.github.barkerd427.wgerwear.core.sync.UploadStatus
import io.github.barkerd427.wgerwear.core.sync.answer
import io.github.barkerd427.wgerwear.core.sync.kvGet
import io.github.barkerd427.wgerwear.core.sync.kvSet
import io.github.barkerd427.wgerwear.core.sync.recordFailure
import io.github.barkerd427.wgerwear.core.sync.recordProblem
import io.github.barkerd427.wgerwear.core.sync.recordSuccess
import io.github.barkerd427.wgerwear.core.sync.syncProblemOf
import io.github.barkerd427.wgerwear.core.sync.uploadStatusOf
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.request.parameter
import io.ktor.client.request.preparePost
import io.ktor.client.request.preparePut
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The watch's heart-rate queue (F5, F15, F16, F17) and its writer to wger.
 *
 * Samples are stored in the local-only `hr_buffer`, one row per post-bucket sample, with the measurement
 * row id and `external_id = uuid7(t)` minted on insert. [upload] sends each pending row with its own
 * `PUT /api/v2/upload-powersync-data` (table `measurements_measurement`), independent of the PowerSync
 * CRUD queue, so a refused HR row never holds up session and log uploads.
 *
 * Outcomes per row: a 2xx JSON object without `error`, or the duplicate-`external_id` answer ->
 * accepted, row deleted; 401 or 403 -> [TokenGate] (one refresh and retry; a second one asks for
 * sign-in and stops, rows stay pending); a `details.category` error -> the cached category is
 * cleared and the upload stops (rows pending, re-resolved next time); any other 200 `{error}` ->
 * parked as `refused`, counted in `kv["hr_refused"]`, never retried; every other status (400, 404, 5xx,
 * 408/409/425/429, 3xx ...), a 2xx that is not a (small) JSON object, or a network error -> stop, rows
 * stay pending and the reason is recorded for the HR queue in [health].
 *
 * [enabled] is the production HR gate (`BuildConfig.HR_SINK_ALLOWED`, F6): when false nothing is ever
 * sent. Whatever the gate, [purge] drops every row whose sample is older than 30 days, pending
 * (paused for a sign-in or an outage) or parked, and logs the count (W-13): HR is not kept on the
 * watch longer than that.
 *
 * wger's upload endpoint takes one row per request (2.7 and the device-source branch: `{table,
 * data}` with one object), so there is no batch upload; [upload] takes a per-run bound instead (W-17).
 */
class HrSink(
    private val db: PowerSyncDatabase,
    private val http: HttpClient,
    private val baseUrl: String,
    tokens: AccessTokens,
    private val clock: Clock,
    val enabled: Boolean,
    private val device: HrDevice = HrDevice(vendor = "unknown", model = "unknown", app = "wger-wear"),
    private val health: SyncHealth? = null,
) {
    // T7-403: wger's upload view answers 403 to an unauthenticated request, so 403 is an auth failure
    // (refresh once, then sign in and pause), never a refusal that parks rows.
    private val gate = TokenGate(tokens, authStatuses = setOf(401, 403))
    private val uploading = Mutex()

    /**
     * The id of the user's `heart_rate` category: from `kv`, else `GET
     * /api/v2/measurement-category/?metric_type=heart_rate` (filter present in wger 2.7), else created
     * with POST; a 400 (one heart_rate category per user, created meanwhile) means GET again.
     */
    suspend fun ensureCategory(): String = try {
        resolveCategory()
    } catch (e: Throwable) {
        health.recordFailure(SyncQueue.HR, e)
        throw e
    }

    private suspend fun resolveCategory(): String {
        kvGet(db, KV_CATEGORY)?.let { return it }
        val id = findCategory() ?: run {
            val res = gate.send(Answer::status) { token ->
                http.preparePost("$baseUrl/api/v2/measurement-category/") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(
                        buildJsonObject {
                            put("name", JsonPrimitive(HrContract.CATEGORY_NAME))
                            put("unit", JsonPrimitive(HrContract.CATEGORY_UNIT))
                            put("metric_type", JsonPrimitive(HrContract.METRIC_TYPE))
                        }.toString(),
                    )
                }.answer()
            }
            when {
                uploadStatusOf(res.status) == UploadStatus.SUCCESS ->
                    (res.json ?: throw NotJsonAnswerException("measurement-category")).getValue("id").jsonPrimitive.content
                res.status == 400 -> findCategory() ?: throw UploadHttpException(400, "measurement-category conflict")
                else -> throw UploadHttpException(res.status, "measurement-category")
            }
        }
        kvSet(db, KV_CATEGORY, id)
        return id
    }

    private suspend fun findCategory(): String? {
        val res = gate.send(Answer::status) { token ->
            http.prepareGet("$baseUrl/api/v2/measurement-category/") {
                bearerAuth(token)
                parameter("metric_type", HrContract.METRIC_TYPE)
            }.answer()
        }
        if (uploadStatusOf(res.status) != UploadStatus.SUCCESS) throw UploadHttpException(res.status, "measurement-category")
        val root = res.json ?: throw NotJsonAnswerException("measurement-category")
        val results = root["results"] as? JsonArray ?: return null
        // Filter again locally: a server that ignored the filter must not hand us another category.
        return results.mapNotNull { it as? JsonObject }
            .firstOrNull { (it["metric_type"] as? JsonPrimitive)?.content == HrContract.METRIC_TYPE }
            ?.get("id")?.jsonPrimitive?.content
    }

    /**
     * Queues one post-bucket sample: invalid bpm is dropped; a sample already stored for the same
     * `(session_id, kind, t)` is not stored again; otherwise one `pending` row whose `external_id` is
     * minted now and never changes.
     */
    suspend fun buffer(sessionId: String?, kind: String, s: HrSample) {
        require(kind in HrContract.KINDS) { "unknown HR kind $kind" }
        if (!HrContract.valid(s)) return
        val t = s.t.toEpochMilli()
        db.execute(
            "INSERT INTO hr_buffer (id, session_id, kind, t, bpm, external_id, status) " +
                "SELECT ?, ?, ?, ?, ?, ?, 'pending' " +
                "WHERE NOT EXISTS (SELECT 1 FROM hr_buffer WHERE session_id IS ? AND kind = ? AND t = ?)",
            listOf(uuid7(t), sessionId, kind, t, s.bpm, uuid7(t), sessionId, kind, t),
        )
    }

    /**
     * End of a session or talk-test recording (after the caller buffered `BucketBuffer.flush()`): uploads
     * at most [maxRows] pending rows, oldest first.
     */
    suspend fun record(sessionId: String?, kind: String, maxRows: Int = Int.MAX_VALUE): Int {
        require(kind in HrContract.KINDS) { "unknown HR kind $kind" }
        return upload(maxRows)
    }

    private data class Row(val id: String, val sessionId: String?, val kind: String, val t: Long, val bpm: Long, val externalId: String)

    private enum class Outcome { ACCEPTED, REFUSED, STOP }

    /**
     * Uploads pending rows oldest first, at most [maxRows] of them (W-17: the background worker's
     * bounded share of its budget; the rest stay pending for the next run); returns how many were
     * accepted. Never throws for network or auth. Calls are serialized, so a row is never sent (or
     * counted as refused) twice at once.
     */
    suspend fun upload(maxRows: Int = Int.MAX_VALUE): Int = if (!enabled) 0 else uploading.withLock { uploadPending(maxRows) }

    /** Pending rows waiting for upload. */
    suspend fun pendingCount(): Long = db.get("SELECT count(*) FROM hr_buffer WHERE status = 'pending'") { it.getLong(0) ?: 0L }

    private suspend fun uploadPending(maxRows: Int): Int {
        var accepted = 0
        try {
            val category = ensureCategory()
            val rows = db.getAll(
                "SELECT id, session_id, kind, t, bpm, external_id FROM hr_buffer WHERE status = 'pending' ORDER BY t, id LIMIT ?",
                listOf(maxRows.toLong()),
            ) { Row(it.getString("id"), it.getStringOptional("session_id"), it.getString("kind"), it.getLong("t"), it.getLong("bpm"), it.getString("external_id")) }
            for (row in rows) {
                when (send(category, row)) {
                    Outcome.ACCEPTED -> {
                        db.execute("DELETE FROM hr_buffer WHERE id = ?", listOf(row.id))
                        if (accepted++ == 0) health.recordSuccess(SyncQueue.HR)
                    }
                    Outcome.REFUSED -> db.writeTransactionAsync { tx ->
                        tx.executeAsync("UPDATE hr_buffer SET status = 'refused' WHERE id = ?", listOf(row.id))
                        tx.kvSet(KV_REFUSED, ((tx.kvGet(KV_REFUSED)?.toIntOrNull() ?: 0) + 1).toString())
                    }
                    Outcome.STOP -> break
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SignInRequiredException) {
            // needsSignIn() was called once by the gate; rows stay pending until a new token exists.
        } catch (e: Exception) {
            // Network error, a bad answer, or no category yet: rows stay pending for the next upload().
            health.recordProblem(SyncQueue.HR, syncProblemOf(e) ?: SyncProblem.SERVER_ERROR)
        }
        return accepted
    }

    private suspend fun send(category: String, row: Row): Outcome {
        val t = Instant.ofEpochMilli(row.t)
        val body = buildJsonObject {
            put("table", JsonPrimitive("measurements_measurement"))
            put("op", JsonPrimitive("PUT"))
            put("id", JsonPrimitive(row.id))
            put(
                "data",
                buildJsonObject {
                    put("id", JsonPrimitive(row.id))
                    put("category", category.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(category))
                    put("date", JsonPrimitive(t.toString()))
                    put("value", JsonPrimitive(row.bpm))
                    put("source", JsonPrimitive(HrContract.SOURCE))
                    put("external_id", JsonPrimitive(row.externalId))
                    put("extra_data", JsonPrimitive(HrContract.extraData(device.vendor, device.model, device.app, row.kind, row.sessionId)))
                },
            )
        }.toString()
        val res = gate.send(Answer::status) { token ->
            http.preparePut("$baseUrl/api/v2/upload-powersync-data") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(body)
            }.answer()
        }
        val code = res.status
        return when (uploadStatusOf(code)) {
            UploadStatus.SUCCESS -> {
                // Accepted only for a JSON object; an HTML page from a proxy or an empty body is not an answer.
                val obj = res.json ?: return stop(SyncProblem.BAD_ANSWER)
                val error = obj["error"]
                val details = obj["details"]
                when {
                    error == null || error is JsonNull -> Outcome.ACCEPTED
                    isDuplicateExternalId(details) -> Outcome.ACCEPTED
                    isCategoryError(details) -> {
                        // The cached category was deleted or recreated: resolve it again next time.
                        db.execute("DELETE FROM kv WHERE id = ?", listOf(KV_CATEGORY))
                        Outcome.STOP
                    }
                    else -> Outcome.REFUSED
                }
            }
            // Every other status keeps the row: only a 2xx or 404 body is read (both bounded), and none is a refusal.
            UploadStatus.TRANSIENT -> stop(if (code in 300..399) SyncProblem.BAD_ANSWER else SyncProblem.SERVER_ERROR)
            UploadStatus.KEEP -> stop(SyncProblem.SERVER_ERROR) // 401/403 never get here: the gate retried or threw
        }
    }

    private suspend fun stop(problem: SyncProblem): Outcome {
        health.recordProblem(SyncQueue.HR, problem)
        return Outcome.STOP
    }

    /**
     * Drops rows whose sample is older than [keepDays] days and returns how many: parked (`refused`)
     * rows, and pending ones too, also while the queue is paused for a sign-in or an outage (W-13, data
     * at rest on the watch: see docs/architecture.md). Accepted rows are already deleted. Anything
     * dropped is logged with its count.
     */
    suspend fun purge(keepDays: Int = 30): Int {
        val cutoff = clock.instant().minus(Duration.ofDays(keepDays.toLong())).toEpochMilli()
        val where = "t < ?"
        val dropped = db.writeTransactionAsync { tx ->
            val n = tx.getAsync("SELECT count(*) FROM hr_buffer WHERE $where", listOf(cutoff)) { it.getLong(0) ?: 0L }
            if (n > 0) {
                // Pending rows dropped unsent are told to the user; refused ones are already in KV_REFUSED.
                recordExpired(tx, tx.getAsync("SELECT count(*) FROM hr_buffer WHERE $where AND status = 'pending'", listOf(cutoff)) { it.getLong(0) ?: 0L })
                tx.executeAsync("DELETE FROM hr_buffer WHERE $where", listOf(cutoff))
            } else {
                clearExpiredNotice(tx)
            }
            n.toInt()
        }
        if (dropped > 0) log.info("hr_buffer purge: dropped $dropped row(s) older than $keepDays days (enabled=$enabled)")
        return dropped
    }

    /** Adds [n] pending rows to the expired count; a notice older than [EXPIRED_SHOWN_DAYS] days starts again. */
    private suspend fun recordExpired(tx: ConnectionContext, n: Long) {
        if (n <= 0) return
        val now = clock.millis()
        val shown = tx.kvGet(KV_EXPIRED_AT)?.toLongOrNull()?.takeIf { now - it < Duration.ofDays(EXPIRED_SHOWN_DAYS.toLong()).toMillis() }
        val before = if (shown != null) tx.kvGet(KV_EXPIRED)?.toLongOrNull() ?: 0L else 0L
        tx.kvSet(KV_EXPIRED, (before + n).toString())
        tx.kvSet(KV_EXPIRED_AT, now.toString())
    }

    /** Deletes the expired notice once it is older than [EXPIRED_SHOWN_DAYS] days; writes nothing otherwise. */
    private suspend fun clearExpiredNotice(tx: ConnectionContext) {
        val at = tx.kvGet(KV_EXPIRED_AT)?.toLongOrNull() ?: return
        if (clock.millis() - at >= Duration.ofDays(EXPIRED_SHOWN_DAYS.toLong()).toMillis()) {
            tx.executeAsync("DELETE FROM kv WHERE id IN (?, ?)", listOf(KV_EXPIRED, KV_EXPIRED_AT))
        }
    }

    companion object {
        private val log: Logger = Logger.getLogger(HrSink::class.java.name)

        /** W-17: HR rows per run (one request each); about 25 minutes of a 5 s-bucket workout. */
        const val HR_PER_RUN = 300

        const val KV_CATEGORY = "hr_category"
        const val KV_REFUSED = "hr_refused"
        const val KV_EXPIRED = "hr_expired"
        const val KV_EXPIRED_AT = "hr_expired_at"

        /** Days the expired-rows notice stays after the last expiry. */
        const val EXPIRED_SHOWN_DAYS = 30

        /**
         * The recorded duplicate answer (F16), for a known external_id with a new row id:
         * 200 `{"error": "Validation failed", "details": {"non_field_errors": ["The fields category,
         * source, external_id must make a unique set."]}}`. The `"device" is not a valid choice` answer
         * (stock server) has its error under `details.source` and is a refusal.
         */
        /** A validation error on the `category` field, e.g. `{"category": ["Invalid pk \"5\" - object does not exist."]}`. */
        internal fun isCategoryError(details: JsonElement?): Boolean = (details as? JsonObject)?.containsKey("category") == true

        internal fun isDuplicateExternalId(details: JsonElement?): Boolean {
            val nonField = (details as? JsonObject)?.get("non_field_errors") as? JsonArray ?: return false
            return nonField.any { msg ->
                val text = (msg as? JsonPrimitive)?.content ?: return@any false
                "external_id" in text && "must make a unique set" in text
            }
        }
    }
}
