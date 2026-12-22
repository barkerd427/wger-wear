package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readRemaining
import java.io.IOException
import java.time.Clock
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Why the last upload of a queue failed, in the words the screens show. A queue with no problem has no record. */
enum class SyncProblem(val words: String) {
    UNREACHABLE("Can't reach the server"),
    SERVER_ERROR("The server had a problem"),
    BAD_ANSWER("Server not answering properly"),
}

/** The two upload queues; each keeps its own problem record in `kv`, so one never hides the other's. */
enum class SyncQueue(val kvKey: String) {
    CRUD("sync_problem_crud"),
    HR("sync_problem_hr"),
}

/**
 * What a stopped sync run puts back: the problem records of [SyncQueue] as they were when the run started.
 * [SyncHealth] implements it; the worker's seam ([io.github.barkerd427.wgerwear.work.RunDeps]) takes this type.
 */
interface StopRestore {
    suspend fun snapshot(): Map<SyncQueue, String?>

    suspend fun restore(snapshot: Map<SyncQueue, String?>, only: SyncProblem)
}

/** A non-success HTTP status from an upload or credential request. The message never carries a body. */
class UploadHttpException(val status: Int, what: String) : IllegalStateException("$what: HTTP $status")

/** A 2xx that is not a (small enough) JSON object: a login page, an empty body, an endless stream. */
class NotJsonAnswerException(what: String) : IllegalStateException("$what: not a JSON object answer")

/** How an upload answer is acted on. There is no permanent status class: only a 200 `{error}` parks a row. */
enum class UploadStatus { SUCCESS, TRANSIENT, KEEP }

/** 2xx: the body decides. 401 and 403: not accepted, the token gate owns them. Anything else keeps the row and retries. */
fun uploadStatusOf(code: Int): UploadStatus = when (code) {
    in 200..299 -> UploadStatus.SUCCESS
    401, 403 -> UploadStatus.KEEP
    else -> UploadStatus.TRANSIENT
}

/** The problem to record for a failed upload, or null when it is not a server or network problem. */
fun syncProblemOf(e: Throwable): SyncProblem? = when {
    e is CancellationException -> null
    e is SignInRequiredException -> null
    e is NotJsonAnswerException -> SyncProblem.BAD_ANSWER
    e is UploadHttpException -> if (e.status in 300..399) SyncProblem.BAD_ANSWER else SyncProblem.SERVER_ERROR
    e is IOException -> SyncProblem.UNREACHABLE
    else -> SyncProblem.SERVER_ERROR
}

/** The most an answer is read: wger's upload and category answers are a few hundred bytes. */
const val MAX_ANSWER_BYTES = 65_536

/**
 * [status], and the body as a JSON object when this was a 2xx or a 404 whose body fit the limit; otherwise null.
 * [contentType] is the `Content-Type` header as sent, whatever the status.
 */
data class Answer(val status: Int, val json: JsonObject?, val contentType: String? = null)

/** At most [maxBytes] of the channel, or null when it holds more: reads no more than `maxBytes + 1` bytes. */
internal suspend fun ByteReadChannel.readBounded(maxBytes: Int): ByteArray? {
    val bytes = readRemaining(maxBytes + 1L).readByteArray()
    return if (bytes.size > maxBytes) null else bytes
}

/**
 * Executes the request and reads at most [maxBytes] of a 2xx or 404 body, streaming (Ktor 3.5.2 otherwise buffers
 * all of it). A declared length over the limit is not read at all; any status but 2xx and 404 is not read. Leaving
 * `execute` discards the rest of the body.
 */
suspend fun HttpStatement.answer(maxBytes: Int = MAX_ANSWER_BYTES): Answer = execute { r ->
    val status = r.status.value
    val type = r.headers[HttpHeaders.ContentType]
    if (uploadStatusOf(status) != UploadStatus.SUCCESS && status != 404) return@execute Answer(status, null, type)
    val declared = r.contentLength()
    if (declared != null && declared > maxBytes) {
        // Not read at all, and not drained either: leaving execute would otherwise read the rest, which may never end.
        r.cancel()
        return@execute Answer(status, null, type)
    }
    val channel = r.bodyAsChannel()
    val bytes = channel.readBounded(maxBytes)
    if (bytes == null) {
        channel.cancel()
        return@execute Answer(status, null, type)
    }
    val text = bytes.toString(Charsets.UTF_8)
    Answer(status, runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull(), type)
}

/**
 * Each queue's last upload problem, in `kv` (one key per queue), so the screens can say why rows wait.
 * [write] is the test seam; a null value deletes the key.
 */
class SyncHealth(
    private val db: PowerSyncDatabase,
    @Suppress("unused") private val clock: Clock,
    private val write: suspend (key: String, value: String?) -> Unit = { key, value ->
        if (value == null) db.execute("DELETE FROM kv WHERE id = ?", listOf(key)) else kvSet(db, key, value)
    },
) : StopRestore {
    private fun parse(stored: String?): SyncProblem? = SyncProblem.entries.firstOrNull { it.name == stored }

    suspend fun current(q: SyncQueue): SyncProblem? = parse(kvGet(db, q.kvKey))

    /** Records [p] for [q]; writes only when the stored value differs. */
    suspend fun failed(q: SyncQueue, p: SyncProblem) {
        if (kvGet(db, q.kvKey) != p.name) write(q.kvKey, p.name)
    }

    /** Clears [q]'s record; writes only when one is present. */
    suspend fun succeeded(q: SyncQueue) {
        if (kvGet(db, q.kvKey) != null) write(q.kvKey, null)
    }

    /** The stored value of every queue (an unknown name included), to [restore] later. */
    override suspend fun snapshot(): Map<SyncQueue, String?> = SyncQueue.entries.associateWith { kvGet(db, it.kvKey) }

    /** Puts each queue back to its [snapshot] value, only where it now reads [only] and differs. */
    override suspend fun restore(snapshot: Map<SyncQueue, String?>, only: SyncProblem) {
        for (q in SyncQueue.entries) {
            val before = snapshot[q]
            if (current(q) == only && before != only.name) write(q.kvKey, before)
        }
    }

    /** The queues that currently have a problem. */
    fun watch(): Flow<Map<SyncQueue, SyncProblem>> =
        db.watch("SELECT id, value FROM kv WHERE id IN (${SyncQueue.entries.joinToString { "?" }})", SyncQueue.entries.map { it.kvKey }) {
            (it.getString(0) ?: "") to (it.getString(1) ?: "")
        }.map { rows ->
            buildMap {
                for (q in SyncQueue.entries) {
                    parse(rows.firstOrNull { it.first == q.kvKey }?.second)?.let { put(q, it) }
                }
            }
        }
}

private val healthLog: Logger = Logger.getLogger(SyncHealth::class.java.name)

/** Records the problem [e] stands for. A failure to write is logged by class name and never replaces [e]. */
internal suspend fun SyncHealth?.recordFailure(q: SyncQueue, e: Throwable) {
    recordProblem(q, syncProblemOf(e) ?: return)
}

/** Records [problem] for [q]. A failure to write is logged by class name only. */
internal suspend fun SyncHealth?.recordProblem(q: SyncQueue, problem: SyncProblem) {
    this ?: return
    try {
        failed(q, problem)
    } catch (w: Exception) {
        healthLog.warning("could not record the ${q.name} sync problem: ${w.javaClass.simpleName}")
    }
}

/** Clears [q]'s record. A failure to write is logged by class name only. */
internal suspend fun SyncHealth?.recordSuccess(q: SyncQueue) {
    this ?: return
    try {
        succeeded(q)
    } catch (w: Exception) {
        healthLog.warning("could not clear the ${q.name} sync problem: ${w.javaClass.simpleName}")
    }
}
