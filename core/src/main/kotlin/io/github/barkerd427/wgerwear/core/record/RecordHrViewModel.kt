package io.github.barkerd427.wgerwear.core.record

import io.github.barkerd427.wgerwear.core.hr.BucketBuffer
import io.github.barkerd427.wgerwear.core.hr.HrContract
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.hr.bucketFor
import io.github.barkerd427.wgerwear.core.session.HrReading
import io.github.barkerd427.wgerwear.core.session.IDLE_AFTER
import io.github.barkerd427.wgerwear.core.session.IDLE_ANSWER
import io.github.barkerd427.wgerwear.core.session.HR_FINISH_LIMIT_MS
import io.github.barkerd427.wgerwear.core.session.IDLE_FINAL_WARNING
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.logging.Logger

sealed interface RecordState {
    /** Opening: nothing recorded yet. */
    data object Idle : RecordState

    /** Recording since [startedAtElapsedMs] (elapsed clock); the stage clock runs in [stageMinutes] stages. */
    data class Recording(val startedAtElapsedMs: Long, val stageMinutes: Int) : RecordState

    /** No interaction for a long time: "Continue" or Stop; no answer ends the recording. Still recording. */
    data class IdlePrompt(val startedAtElapsedMs: Long, val stageMinutes: Int) : RecordState

    /**
     * Ended. [text] is the chat's `talk_safety` after a user Stop or an early end (idle end, the watch
     * ended the exercise), [RECORDING_SAVED] when the protocol's full length was recorded, or
     * [HR_UNAVAILABLE] when heart rate could not start.
     */
    data class Stopped(val text: String, val note: String? = null) : RecordState

    /** Another account signed in, or the user signed out: ended without further writes. */
    data object Ended : RecordState
}

sealed interface RecordEvent {
    /** A stage of [RecordState.Recording.stageMinutes] ended; [stage] is the one now starting (the watch vibrates). */
    data class StageOver(val stage: Int) : RecordEvent

    /** The idle prompt appeared (the watch vibrates). */
    data object IdlePrompt : RecordEvent

    /** One minute before the idle prompt ends the recording. */
    data object IdleFinalWarning : RecordEvent
}

/** Lifecycle callbacks for the app (Health Services WALK exercise, foreground service). */
interface RecordHooks {
    /** The recording started: start the exercise and the foreground service. */
    suspend fun onStarted() {}

    /** The recording ends: stop the exercise before the open second is flushed. */
    suspend fun onStopping() {}

    /** The account changed under the recording. */
    fun onEnded() {}

    /** After [onStopping]: the end's heart-rate upload returned (or failed, timed out, or the account changed). */
    fun afterHeartRateRecorded() {}

    companion object {
        val NONE = object : RecordHooks {}
    }
}

const val NOTE_IDLE_RECORDING = "Recording ended after no answer"
const val NOTE_WATCH_ENDED_RECORDING = "The watch stopped heart rate tracking; the recording was saved"

/** The end after the protocol's full length (max stages × stage minutes + [CAP_MARGIN_MS]): neutral, no safety text. */
const val RECORDING_SAVED = "Recording saved"

/** Heart rate could not start (no Health Services, refused): the recording ends at once. */
const val HR_UNAVAILABLE = "Heart rate off: the recording ended"

/** Margin after the last stage's end before the recording ends by itself (fix M1). */
const val CAP_MARGIN_MS = 2 * 60_000L

/** W-6: how long the end waits for the exercise to stop before it flushes and records anyway (above the app's own stop + drain bounds, 8 s + 5 s). */
const val STOP_LIMIT_MS = 15_000L

/** The 1-based stage at [elapsedMs] into a recording with stages of [stageMinutes]. */
fun stageOf(elapsedMs: Long, stageMinutes: Int): Int = (elapsedMs.coerceAtLeast(0) / (stageMinutes * 60_000L)).toInt() + 1

/**
 * The heart-rate recording for the chat's talk test (decision 13). The chat runs the whole protocol;
 * the watch only records heart rate, shows a stage clock (stages of `copy.talkStageMinutes`, the
 * published talk-test parameter, compiled in), vibrates at each stage end and offers Stop, which shows
 * the chat's `talk_safety` and ends the recording. The watch asks nothing.
 *
 * Samples pass through `BucketBuffer(1)` as they arrive and each closed second goes to
 * `HrSink.buffer(null, "talk_test", s)` (one `hr_buffer` row with its `external_id`, F5). The end
 * stops the exercise, buffers the open second, then calls `HrSink.record(null, "talk_test")`
 * (bounded by `HR_PER_RUN` rows and [finishLimitMs]) and tells `RecordHooks.afterHeartRateRecorded`.
 *
 * Shared with the session: the account gate (every write in `ifCurrent(epoch)`, the upload under
 * [syncLock]; an account change ends the recording with nothing more written), and the idle end on the
 * elapsed clock ([IDLE_AFTER] without an answer raises the prompt, [IDLE_ANSWER] later it ends).
 */
class RecordHrViewModel(
    private val sink: HrSink,
    private val clock: Clock,
    private val copy: TalkCopy,
    private val gate: AccountGate,
    private val syncLock: Mutex,
    private val scope: CoroutineScope,
    private val elapsed: ElapsedClock,
    private val hooks: RecordHooks = RecordHooks.NONE,
    /** The talk-test protocol's stage count: `talk_max_stages` from the shared copy (W-18), the recording's cap. */
    maxStages: Int = copy.talkMaxStages,
    /** The stage and idle ticker (null: the caller drives [tick], as tests do). */
    private val tickEveryMs: Long? = 1_000,
    /** W-6: the bound on `hooks.onStopping()` (the exercise stop); the flush and upload follow regardless. */
    private val stopLimitMs: Long = STOP_LIMIT_MS,
    /** The bound on the end's heart-rate upload, the wait for the sync lock included. */
    private val finishLimitMs: Long = HR_FINISH_LIMIT_MS,
) {
    private val epoch = gate.epoch.value
    /** Fix M1: nothing is recorded after max stages × stage minutes + 2 min; the idle end stays as the backstop. */
    private val capMs = maxStages * copy.talkStageMinutes * 60_000L + CAP_MARGIN_MS
    private val actions = Mutex()
    private val bucketLock = Mutex()
    private val buckets = BucketBuffer(bucketFor(KIND))

    private val _state = MutableStateFlow<RecordState>(RecordState.Idle)
    val state: StateFlow<RecordState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<RecordEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<RecordEvent> = _events.asSharedFlow()

    private val _reading = MutableStateFlow<HrReading?>(null)
    /** The latest valid reading with its sample time, for the screen. */
    val reading: StateFlow<HrReading?> = _reading.asStateFlow()

    private val _bpm = MutableStateFlow<Int?>(null)
    /** The latest valid reading, for the screen. */
    val bpm: StateFlow<Int?> = _bpm.asStateFlow()

    /** Samples are stored only between the start and the end's flush. */
    @Volatile private var open = false
    @Volatile private var startMs = 0L
    /** The start as an instant: the cap compares each sample's own time with it (W-8). */
    @Volatile private var startAt: Instant = Instant.EPOCH
    @Volatile private var stageAnnounced = 1
    @Volatile private var lastContinueMs = 0L
    @Volatile private var promptAtMs = 0L
    @Volatile private var warnedFinal = false
    private var tickJob: Job? = null

    private val epochJob: Job = scope.launch {
        gate.epoch.first { it != epoch }
        tickJob?.cancel()
        open = false
        val before = _state.getAndUpdate { if (it.over()) it else RecordState.Ended }
        if (!before.over()) hooks.onEnded()
    }

    private fun RecordState.over() = this is RecordState.Stopped || this == RecordState.Ended

    /** Recording or prompting: the exercise runs and samples are stored. */
    fun isLive(): Boolean = _state.value.let { it is RecordState.Recording || it is RecordState.IdlePrompt }

    private fun ended() = gate.epoch.value != epoch || _state.value == RecordState.Ended

    private fun move(s: RecordState) {
        _state.update { if (gate.epoch.value != epoch) RecordState.Ended else s }
        if (_state.value.over()) release()
    }

    private fun release() {
        tickJob?.cancel()
        if (_state.value != RecordState.Ended) epochJob.cancel()
    }

    /** The screen was closed for good (or the recording replaced). */
    fun close() {
        tickJob?.cancel()
        epochJob.cancel()
    }

    /** Starts recording at once. */
    suspend fun begin() = actions.withLock {
        if (_state.value != RecordState.Idle || ended()) return@withLock
        startMs = elapsed.elapsedMs()
        startAt = clock.instant()
        lastContinueMs = startMs
        stageAnnounced = 1
        open = true
        move(RecordState.Recording(startMs, copy.talkStageMinutes))
        if (ended()) return@withLock
        hooks.onStarted()
        tickEveryMs?.let { period ->
            tickJob = scope.launch {
                while (true) {
                    delay(period)
                    tick()
                }
            }
        }
    }

    /**
     * One Health Services sample: shown at once; stored per second while recording. The cap (W-8)
     * compares the sample's own time, so the final batch drained after the cap end still keeps what
     * was measured before it.
     */
    suspend fun add(s: HrSample) {
        if (!open || !s.t.isBefore(startAt.plusMillis(capMs))) return
        if (HrContract.valid(s)) {
            _reading.value = HrReading(s.bpm, s.t)
            _bpm.value = s.bpm
        }
        bucketLock.withLock {
            if (!open) return
            val closed = buckets.add(s) ?: return
            gate.ifCurrent(epoch) { sink.buffer(null, KIND, closed) }
        }
    }

    /** Stop (one tap): the safety text at once, then the exercise ends, the open second is flushed and recorded. */
    suspend fun stop(): Int = end(copy.talkSafety, null)

    /** Health Services ended the exercise on its own: the recording ends, what was recorded is kept. */
    suspend fun endedByWatch(): Int = end(copy.talkSafety, NOTE_WATCH_ENDED_RECORDING)

    /** Fix M4: heart rate could not start; the recording ends cleanly and says "Heart rate off". */
    suspend fun endWithoutHeartRate(): Int = end(HR_UNAVAILABLE, null)

    private suspend fun end(text: String, note: String?): Int {
        val ending = actions.withLock {
            if (!isLive() || ended()) return@withLock false
            move(RecordState.Stopped(text, note))
            // W-6: a stop that never completes (a binder future) must not hold the end or the flush.
            withTimeoutOrNull(stopLimitMs) { hooks.onStopping() } ?: log.warning("exercise stop did not finish within $stopLimitMs ms")
            bucketLock.withLock {
                open = false
                buckets.flush()?.let { last -> gate.ifCurrent(epoch) { sink.buffer(null, KIND, last) } }
            }
            true
        }
        if (!ending) return 0
        // The upload sends rows with the current token: under the lock every account switch holds. It is
        // bounded (rows and time, the lock wait included); the hold sends the rest and is told in any case.
        return try {
            withTimeoutOrNull(finishLimitMs) {
                syncLock.withLock { if (gate.epoch.value != epoch) 0 else sink.record(null, KIND, HrSink.HR_PER_RUN) }
            } ?: 0
        } finally {
            hooks.afterHeartRateRecorded()
        }
    }

    /** "Continue" on the idle prompt. */
    suspend fun continueRecording() = actions.withLock {
        val s = _state.value
        if (s is RecordState.IdlePrompt && !ended()) {
            lastContinueMs = elapsed.elapsedMs()
            warnedFinal = false
            move(RecordState.Recording(s.startedAtElapsedMs, s.stageMinutes))
        }
    }

    /** Stage vibrations and the idle rule, on the elapsed clock. Called by the ticker and the wake-up alarm. */
    suspend fun tick() {
        val endAs: Pair<String, String?>? = actions.withLock {
            val now = elapsed.elapsedMs()
            if (isLive() && now - startMs >= capMs) return@withLock RECORDING_SAVED to null
            when (val s = _state.value) {
                is RecordState.Recording -> {
                    val stage = stageOf(now - startMs, copy.talkStageMinutes)
                    if (stage > stageAnnounced) {
                        stageAnnounced = stage
                        _events.tryEmit(RecordEvent.StageOver(stage))
                    }
                    if (now - lastContinueMs >= IDLE_AFTER.toMillis()) {
                        promptAtMs = now
                        warnedFinal = false
                        move(RecordState.IdlePrompt(s.startedAtElapsedMs, s.stageMinutes))
                        _events.tryEmit(RecordEvent.IdlePrompt)
                    }
                    null
                }
                is RecordState.IdlePrompt -> {
                    if (!warnedFinal && now - promptAtMs >= IDLE_FINAL_WARNING.toMillis()) {
                        warnedFinal = true
                        _events.tryEmit(RecordEvent.IdleFinalWarning)
                    }
                    if (now - promptAtMs >= IDLE_ANSWER.toMillis()) copy.talkSafety to NOTE_IDLE_RECORDING else null
                }
                else -> null
            }
        }
        endAs?.let { (text, note) -> end(text, note) }
    }

    /** The next decision on the elapsed clock (stage end, prompt, second buzz, idle end), for the wake-up alarm. */
    fun nextDeadlineMs(): Long? = when (_state.value) {
        is RecordState.Recording -> minOf(
            startMs + stageAnnounced * copy.talkStageMinutes * 60_000L,
            lastContinueMs + IDLE_AFTER.toMillis(),
            startMs + capMs,
        )
        is RecordState.IdlePrompt -> minOf(
            if (warnedFinal) promptAtMs + IDLE_ANSWER.toMillis() else promptAtMs + IDLE_FINAL_WARNING.toMillis(),
            startMs + capMs,
        )
        else -> null
    }

    companion object {
        private val log: Logger = Logger.getLogger(RecordHrViewModel::class.java.name)

        /** The only kind this mode writes (F22: no other kinds). */
        const val KIND = "talk_test"
    }
}
