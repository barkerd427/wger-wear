package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.crud.UpdateType
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStatusData
import com.powersync.sync.SyncStreamSubscription
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The PowerSync Sync Stream the watch subscribes to (Task 4's sync rules). */
const val WATCH_STREAM = "watch_gym"

/**
 * Connects with the auto-subscribed (default) streams excluded and an explicit subscription to
 * [WATCH_STREAM], so routines, sessions and logs are not synced twice (PowerSync Kotlin 1.15.2:
 * `SyncOptions.includeDefaultStreams = false`, `PowerSyncDatabase.syncStream(name).subscribe()`; the
 * sync request then carries `streams: {include_defaults: false, subscriptions: [{stream: "watch_gym"}]}`).
 *
 * The returned subscription is kept (not unsubscribed) on purpose: the stream should stay subscribed
 * across connections; subscribing again with the same name reuses the stored subscription.
 * [syncClient] replaces the SDK's own HTTP client (tests); it must be configured with
 * `configureSyncHttpClient()`.
 */
suspend fun connectWatch(
    db: PowerSyncDatabase,
    connector: WgerConnector,
    syncClient: HttpClient? = null,
    crudThrottleMs: Long = 1000L,
    retryDelayMs: Long = 5000L,
): SyncStreamSubscription {
    val subscription = db.syncStream(WATCH_STREAM).subscribe()
    val options = if (syncClient == null) {
        SyncOptions(includeDefaultStreams = false)
    } else {
        SyncOptions(includeDefaultStreams = false, clientConfiguration = SyncClientConfiguration.ExistingClient(syncClient))
    }
    db.connect(connector, crudThrottleMs = crudThrottleMs, retryDelayMs = retryDelayMs, options = options)
    return subscription
}

/**
 * Kotlin port of wger-project/flutter lib/powersync/connector.dart against wger 2.7:
 *  - credentials: GET /api/v2/powersync-token (any authenticated credential) -> {token, powersync_url}
 *  - uploads:     one PUT/PATCH/DELETE per op to /api/v2/upload-powersync-data, body {table, data}
 *    a 2xx `{error}` is parked ([onRejected]), then completed. So is a PATCH of `manager_workoutlog` answered 404
 *    with wger's JSON `{"detail": …}` (application/json); every other 404 stays queued. Any other status, or a 2xx
 *    that is not a (small) JSON object = throw, PowerSync retries. Why it failed is recorded per queue in [health].
 *    A throw from [onRejected] leaves the transaction queued.
 *  - 401 or 403 (F17, T7-403): one [AccessTokens.forceRefresh] and a retry; a second one calls
 *    [AccessTokens.needsSignIn], leaves the transaction queued and pauses this queue ([TokenGate])
 *    until a new token is available after sign-in.
 *
 * [tokens] hands out an OIDC access token (allauth.idp.oidc, scope api:write); DRF accepts it on 2.7.
 */
class WgerConnector(
    private val http: HttpClient,
    private val baseUrl: String,
    tokens: AccessTokens,
    private val health: SyncHealth? = null,
    private val onRejected: suspend (CrudRejection) -> Unit,
) : PowerSyncBackendConnector() {
    private val gate = TokenGate(tokens, authStatuses = setOf(401, 403))

    /** A success answer's JSON object; TRANSIENT and KEEP statuses and a 2xx that is no object are problems. */
    private fun Answer.successObject(what: String): JsonObject = when (uploadStatusOf(status)) {
        UploadStatus.SUCCESS -> json ?: throw NotJsonAnswerException(what)
        UploadStatus.TRANSIENT, UploadStatus.KEEP -> throw UploadHttpException(status, what)
    }

    override suspend fun fetchCredentials(): PowerSyncCredentials {
        try {
            val res = gate.send(Answer::status) { token ->
                http.prepareGet("$baseUrl/api/v2/powersync-token") { bearerAuth(token) }.answer()
            }
            val body = res.successObject("powersync-token")
            return PowerSyncCredentials(
                endpoint = body.getValue("powersync_url").jsonPrimitive.content,
                token = body.getValue("token").jsonPrimitive.content,
            )
        } catch (e: Throwable) {
            health.recordFailure(SyncQueue.CRUD, e)
            throw e
        }
    }

    override suspend fun uploadData(database: PowerSyncDatabase) {
        val tx = database.getNextCrudTransaction() ?: return
        try {
            for (op in tx.crud) {
                val record = uploadRecord(op.table, op.id, op.opData?.jsonValues)
                val method = when (op.op) {
                    UpdateType.PUT -> HttpMethod.Put
                    UpdateType.PATCH -> HttpMethod.Patch
                    UpdateType.DELETE -> HttpMethod.Delete
                }
                val res = gate.send(Answer::status) { token ->
                    http.prepareRequest("$baseUrl/api/v2/upload-powersync-data") {
                        this.method = method
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(record.toString())
                    }.answer()
                }
                val notFound = wgerNotFoundDetail(op.table, op.op, res)
                if (notFound != null) {
                    // wger's own "no such row" for an edit: nothing can ever accept it, so park it and move on.
                    onRejected(CrudRejection("${op.table}/${op.id}/${op.clientId}", op.table, op.id, op.op.name, record.toString(), notFound.toString(), res.status))
                    continue
                }
                // Throwing leaves the transaction queued; PowerSync retries with backoff. Only a JSON
                // object is an answer; an HTML page from a proxy or an empty body is not.
                val body = res.successObject("upload ${op.table}/${op.id}")
                val error = body["error"]?.takeUnless { it is JsonNull }
                if (error != null) onRejected(CrudRejection("${op.table}/${op.id}/${op.clientId}", op.table, op.id, op.op.name, record.toString(), error.toString(), res.status))
            }
            tx.complete(null)
        } catch (e: Throwable) {
            health.recordFailure(SyncQueue.CRUD, e)
            throw e
        }
        health.recordSuccess(SyncQueue.CRUD)
    }

    /**
     * The `detail` text when [res] is wger's own not-found reply to a PATCH of a logged set: status 404, an
     * `application/json` media type (parameters ignored) and a JSON object with a `detail` string. Null otherwise.
     */
    private fun wgerNotFoundDetail(table: String, op: UpdateType, res: Answer): JsonPrimitive? {
        if (res.status != 404 || op != UpdateType.PATCH || table != "manager_workoutlog") return null
        val type = res.contentType?.let { runCatching { ContentType.parse(it).withoutParameters() }.getOrNull() }
        if (type != ContentType.Application.Json) return null
        return (res.json?.get("detail") as? JsonPrimitive)?.takeIf { it.isString }
    }

    companion object {
        /** Same transform as the Flutter app: `foo_id` -> `foo` (Django FK names), keep `external_id`. */
        fun uploadRecord(table: String, id: String, data: JsonObject?): JsonObject = buildJsonObject {
            put("table", JsonPrimitive(table))
            put(
                "data",
                buildJsonObject {
                    put("id", JsonPrimitive(id))
                    data?.forEach { (k, v): Map.Entry<String, JsonElement> ->
                        if (k == "id") return@forEach
                        put(if (k.endsWith("_id") && k != "external_id") k.removeSuffix("_id") else k, v)
                    }
                },
            )
        }
    }
}

/**
 * Waits until a sync checkpoint completes after [since] (the `lastSyncedAt` read before connecting).
 *
 * `waitForFirstSync()` only waits for the very first sync of the database: on every later run it returns
 * at once, before the new connection has received anything, so a sync run could read the routines and
 * disconnect before the server's newer rows arrived (found by the Task 13 e2e: a republished routine
 * never reached the watch). The service completes a checkpoint on every connect, which moves
 * `lastSyncedAt`.
 *
 * Callers must bound the wait (`SyncWorker`: the run's 60 s budget): a device clock that steps back, or
 * two checkpoints with one timestamp, would otherwise wait forever. Not `requestCheckpoint().waitForSync()`
 * (Task 13 review M1): in 1.15.2 it is `@ExperimentalCheckpointRequestsApi` and throws
 * `CheckpointRequestException.Disabled` unless the connection uses `CheckpointMode.Requests` (checked
 * against a real client), a protocol change for every sync that was not verified with service 1.26.1.
 */
suspend fun PowerSyncDatabase.awaitCheckpointAfter(since: Instant?) {
    fun done(s: SyncStatusData) = s.lastSyncedAt?.let { since == null || it > since } == true
    if (done(currentStatus)) return
    currentStatus.asFlow().first { done(it) }
}
