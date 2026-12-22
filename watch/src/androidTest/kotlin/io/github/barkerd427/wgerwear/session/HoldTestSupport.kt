package io.github.barkerd427.wgerwear.session

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import io.github.barkerd427.wgerwear.work.KickFrom
import io.github.barkerd427.wgerwear.work.SyncKicker
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.util.Collections
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One scripted answer of [FakeWger]: a status and body, sent after [delayMs]. */
data class Reply(val status: Int, val body: String = """{"status": "ok!"}""", val delayMs: Long = 0)

val OK = Reply(200)
val UNAVAILABLE = Reply(503, "")

/** Answers of one upload queue: [first] in turn, then [then] for every later request. */
class Script(@Volatile var then: Reply = OK) {
    private val first = ArrayDeque<Reply>()

    fun first(vararg replies: Reply): Script = apply { synchronized(first) { first.addAll(replies) } }

    fun next(): Reply = synchronized(first) { first.removeFirstOrNull() } ?: then
}

/**
 * The configured server as the hold tests need it (Ktor MockEngine for `Graph(httpEngine = ...)`): the
 * heart-rate category, and the upload endpoint answered per the body's `table` from [crud] or [hr]. Any
 * other path answers 404 and its path (never a body) goes into [unexpected].
 */
class FakeWger {
    val crud = Script()
    val hr = Script()

    /** Elapsed realtime of each heart-rate upload request. */
    val hrRequests: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    val crudRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val unexpected: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val json = headersOf("Content-Type", "application/json")

    val engine = MockEngine { req ->
        val path = req.url.encodedPath
        when {
            path == "/api/v2/measurement-category/" && req.method == HttpMethod.Get ->
                respond("""{"results":[{"id":7,"metric_type":"heart_rate"}]}""", HttpStatusCode.OK, json)
            path == "/api/v2/measurement-category/" && req.method == HttpMethod.Post ->
                respond("""{"id":7,"metric_type":"heart_rate"}""", HttpStatusCode.Created, json)
            path == "/api/v2/upload-powersync-data" -> {
                val text = (req.body as? TextContent)?.text ?: "{}"
                val table = Json.parseToJsonElement(text).jsonObject["table"]?.jsonPrimitive?.content
                val reply = if (table == "measurements_measurement") {
                    hrRequests += SystemClock.elapsedRealtime()
                    hr.next()
                } else {
                    crudRequests += table ?: "?"
                    crud.next()
                }
                if (reply.delayMs > 0) delay(reply.delayMs)
                respond(reply.body, HttpStatusCode.fromValue(reply.status), json)
            }
            else -> {
                unexpected += path
                respond("", HttpStatusCode.NotFound)
            }
        }
    }
}

/** One wake lock taken through [RecordingWakeLocks]: times on the elapsed clock, notification 41's text then. */
class LockRecord(val tag: String, val timeoutMs: Long, val acquiredAtMs: Long, val textAtAcquire: String?) {
    @Volatile var releasedAtMs: Long? = null
    @Volatile var releases = 0
}

/** Records every acquire and release, and still takes a real lock, so `dumpsys power` agrees. */
class RecordingWakeLocks(private val context: Context) : WakeLocks {
    private val real = PowerWakeLocks(context)
    val records: MutableList<LockRecord> = Collections.synchronizedList(mutableListOf())

    fun of(tag: String): List<LockRecord> = synchronized(records) { records.filter { it.tag == tag } }

    override fun acquire(tag: String, timeoutMs: Long): Held {
        val record = LockRecord(tag, timeoutMs, SystemClock.elapsedRealtime(), ongoingText(context))
        records += record
        val held = real.acquire(tag, timeoutMs)
        return Held {
            synchronized(record) {
                record.releases++
                if (record.releasedAtMs == null) record.releasedAtMs = SystemClock.elapsedRealtime()
            }
            held.release()
        }
    }
}

/** One kick, with what the hold's order depends on: the session's connection and the ongoing notification then. */
data class KickRecord(val from: KickFrom, val atMs: Long, val holdsConnection: Boolean, val ongoing: Boolean)

/** A kicker that records instead of enqueueing (WorkManager never runs a job in these tests). */
class RecordingKicker(private val context: Context, private val holdsConnection: () -> Boolean) : SyncKicker {
    val kicks: MutableList<KickRecord> = Collections.synchronizedList(mutableListOf())

    fun of(from: KickFrom): List<KickRecord> = synchronized(kicks) { kicks.filter { it.from == from } }

    override suspend fun kick(from: KickFrom) {
        kicks += KickRecord(from, SystemClock.elapsedRealtime(), holdsConnection(), ongoingText(context) != null)
    }
}

/** Notification 41's text, or null when it is not shown. */
fun ongoingText(context: Context): String? =
    context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == SessionService.NOTIFICATION_ID }
        ?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

/** The app's log lines (tag `wger-wear`) since [clearLog]. */
fun appLog(): List<String> = shell("logcat -d -s wger-wear").lines()

fun clearLog() {
    shell("logcat -c")
}

private val pollRe = Regex("""hold poll at (\d+)""")
private val endRe = Regex("""hold end (\w+) at (\d+)""")

/** The elapsed ms of each `hold poll at <ms>` line. */
fun pollTimes(): List<Long> = appLog().mapNotNull { pollRe.find(it)?.groupValues?.get(1)?.toLong() }

/** Each `hold end <REASON> at <ms>` line, as (reason, ms). */
fun holdEnds(): List<Pair<String, Long>> = appLog().mapNotNull { line -> endRe.find(line)?.let { it.groupValues[1] to it.groupValues[2].toLong() } }
