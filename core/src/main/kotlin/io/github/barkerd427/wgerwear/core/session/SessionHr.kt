package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.hr.BucketBuffer
import io.github.barkerd427.wgerwear.core.hr.HrContract
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.hr.bucketFor
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The Finish-time heart-rate upload's bound, the wait for the sync lock included; the hold sends the rest. */
const val HR_FINISH_LIMIT_MS = 20_000L

/**
 * A workout's heart rate on its way to wger (F5, F15): samples pass through a 5 s [BucketBuffer] as
 * they arrive; each closed bucket goes to `HrSink.buffer(sessionId, "workout", s)`, which stores it in
 * `hr_buffer` with its `external_id` minted then. [finish] buffers the open bucket and calls
 * `HrSink.record(sessionId, "workout")`, which uploads a bounded share of the queue (the hold after
 * Finish and the HR queue's own retries send the rest).
 *
 * Every write checks the account [epoch] through [gate]; the upload also holds [syncLock], the lock
 * every account switch holds, so rows are never sent with another account's token.
 */
open class SessionHr(
    private val sink: HrSink,
    private val gate: AccountGate,
    private val epoch: Long,
    private val syncLock: Mutex,
) {
    private val buckets = BucketBuffer(bucketFor(KIND))
    private val mutex = Mutex()

    @Volatile var sessionId: String? = null
        private set

    private val _reading = MutableStateFlow<HrReading?>(null)
    /** The latest valid reading with its sample time, for the screens. */
    val reading: StateFlow<HrReading?> = _reading.asStateFlow()

    private val _bpm = MutableStateFlow<Int?>(null)
    /** The latest valid reading, for the screens. */
    val bpm: StateFlow<Int?> = _bpm.asStateFlow()

    /** The session the samples belong to; samples before this are shown but not stored. */
    fun attach(sessionId: String) {
        this.sessionId = sessionId
    }

    suspend fun add(s: HrSample) {
        if (HrContract.valid(s)) {
            _reading.value = HrReading(s.bpm, s.t)
            _bpm.value = s.bpm
        }
        val id = sessionId ?: return
        mutex.withLock {
            val closed = buckets.add(s) ?: return
            gate.ifCurrent(epoch) { sink.buffer(id, KIND, closed) }
        }
    }

    /**
     * Buffers the open bucket, then records (uploads) at most [maxRows] rows within [limitMs], the wait
     * for the sync lock included. Returns how many rows were accepted (0 when the bound ran out); the
     * hold after Finish sends the rest. Open for tests only.
     */
    open suspend fun finish(maxRows: Int = HrSink.HR_PER_RUN, limitMs: Long = HR_FINISH_LIMIT_MS): Int {
        flush()
        return withTimeoutOrNull(limitMs) { record(maxRows) } ?: 0
    }

    /** Closes the open bucket into `hr_buffer` (the exercise has stopped, no later sample can join it). */
    suspend fun flush() {
        val id = sessionId ?: return
        mutex.withLock {
            val last = buckets.flush() ?: return
            gate.ifCurrent(epoch) { sink.buffer(id, KIND, last) }
        }
    }

    /** `HrSink.record(sessionId, "workout", maxRows)` under the sync lock, for the same account only. */
    suspend fun record(maxRows: Int = Int.MAX_VALUE): Int {
        val id = sessionId ?: return 0
        return syncLock.withLock {
            if (gate.epoch.value != epoch) 0 else sink.record(id, KIND, maxRows)
        }
    }

    companion object {
        const val KIND = "workout"
    }
}
