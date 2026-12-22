package io.github.barkerd427.wgerwear.core.sync

import io.ktor.http.headersOf
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

internal val jsonHeaders = headersOf("Content-Type", "application/json")

/** Counts refreshes and sign-in prompts; [token] is what get() hands out. */
internal class FakeTokens(var token: String = "at-1", private val refreshTo: String = "at-2") : AccessTokens {
    var gets = 0
    var refreshes = 0
    var signIns = 0

    override suspend fun get(): String {
        gets++
        return token
    }

    override suspend fun forceRefresh(): String {
        refreshes++
        token = refreshTo
        return token
    }

    override fun needsSignIn() {
        signIns++
    }
}

internal class MutableClock(var now: Instant, private val zone: ZoneId = ZoneId.of("UTC")) : Clock() {
    override fun getZone(): ZoneId = zone
    override fun withZone(zone: ZoneId): Clock = MutableClock(now, zone)
    override fun instant(): Instant = now
}

internal suspend fun awaitUntil(timeoutMs: Long = 15_000, what: String = "condition", cond: suspend () -> Boolean) {
    runCatching {
        withTimeout(timeoutMs) {
            while (!cond()) delay(20)
        }
    }.onFailure { throw AssertionError("timed out waiting for $what", it) }
}

/**
 * A body that never ends: `{"a":"xxxx…` forever, produced only as the reader asks for it. [taken] counts the
 * bytes handed to the reader, so a test can prove how much of an endless answer was read.
 */
// Pinned to Ktor 3.5.2: implements ByteReadChannel, whose `readBuffer` is @InternalAPI; revisit on a Ktor bump.
@OptIn(io.ktor.utils.io.InternalAPI::class)
internal class EndlessBody(private val chunk: Int = 1024) : io.ktor.utils.io.ByteReadChannel {
    val taken = java.util.concurrent.atomic.AtomicLong()
    val chunkSize: Int get() = chunk
    private var first = true
    @Volatile private var cancelled: Throwable? = null
    override val closedCause: Throwable? get() = cancelled
    override val isClosedForRead: Boolean get() = cancelled != null
    override val readBuffer = kotlinx.io.Buffer()

    override suspend fun awaitContent(min: Int): Boolean {
        if (cancelled != null) return false
        while (readBuffer.size < min) {
            val bytes = ByteArray(chunk) { 'x'.code.toByte() }
            if (first) {
                "{\"a\":\"".toByteArray().copyInto(bytes)
                first = false
            }
            readBuffer.write(bytes)
            taken.addAndGet(chunk.toLong())
            kotlinx.coroutines.yield()
        }
        return true
    }

    override fun cancel(cause: Throwable?) {
        cancelled = cause ?: kotlinx.coroutines.CancellationException("cancelled")
    }
}

