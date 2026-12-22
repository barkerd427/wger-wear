package io.github.barkerd427.wgerwear.session

import android.os.SystemClock
import android.util.Log
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.sync.BacklogScope
import io.github.barkerd427.wgerwear.core.sync.ScopeWaiting
import io.github.barkerd427.wgerwear.work.KickFrom
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long the service is kept after Finish (or a recording's Stop) for the uploads to drain, on the elapsed clock. */
val UPLOAD_HOLD: Duration = Duration.ofMinutes(5)

/** The hold's wake lock times out this long after the hold's bound, as a backstop only. */
val HOLD_WAKE_MARGIN: Duration = Duration.ofSeconds(30)

/** The heart-rate upload after each logged set is bounded by this. */
val HR_IN_SESSION_LIMIT: Duration = Duration.ofSeconds(20)

/** The wake lock after each logged set times out after this. */
val SET_UPLOAD_LOCK: Duration = HR_IN_SESSION_LIMIT.plusSeconds(5)

/** One heart-rate attempt during the hold is bounded by this and by the hold's remaining time. */
const val HR_ATTEMPT_CAP_MS = 20_000L

/** Notification 41's text during the hold. */
const val HOLD_TEXT = "Syncing…"

/** Why a hold ended; [ERROR] only when it was cancelled or threw before deciding. */
enum class HoldEnd { DRAINED, BOUND, ACCOUNT, SIGN_IN, ERROR }

/**
 * Whether a hold ends now, and why: the first that applies of an account change, a needed sign-in,
 * drained ([waiting] rows of its scope reached 0 after the Finish-time heart-rate upload returned), and
 * the bound ([heldMs] reached [hold]). [waiting] null: no poll has read a value yet (never drained).
 */
fun holdEnd(waiting: Long?, heartRateRecorded: Boolean, heldMs: Long, epochChanged: Boolean, signedIn: Boolean, hold: Duration = UPLOAD_HOLD): HoldEnd? = when {
    epochChanged -> HoldEnd.ACCOUNT
    !signedIn -> HoldEnd.SIGN_IN
    heartRateRecorded && waiting == 0L -> HoldEnd.DRAINED
    heldMs >= hold.toMillis() -> HoldEnd.BOUND
    else -> null
}

fun holdDone(waiting: Long?, heartRateRecorded: Boolean, heldMs: Long, epochChanged: Boolean, signedIn: Boolean, hold: Duration = UPLOAD_HOLD): Boolean =
    holdEnd(waiting, heartRateRecorded, heldMs, epochChanged, signedIn, hold) != null

private const val HR_RETRY_FIRST_MS = 5_000L
private const val HR_RETRY_MAX_MS = 60_000L

/** The wait before heart-rate retry [attempt] + 1 during a hold: 5, 10, 20, 40 s, then 60 s. */
fun hrRetryDelayMs(attempt: Int): Long =
    if (attempt >= 4) HR_RETRY_MAX_MS else minOf(HR_RETRY_MAX_MS, HR_RETRY_FIRST_MS shl attempt.coerceAtLeast(0))

/** One heart-rate attempt's bound: [HR_ATTEMPT_CAP_MS] and what is left of [hold] after [heldMs], at least 0. */
fun hrAttemptLimitMs(heldMs: Long, hold: Duration = UPLOAD_HOLD): Long =
    minOf(HR_ATTEMPT_CAP_MS, hold.toMillis() - heldMs).coerceAtLeast(0)

/** The network is back: queue entries left since the last attempt, or the last attempt uploaded rows. */
fun hrProgress(crudAtLastTry: Long, crudNow: Long, lastUploaded: Int): Boolean = crudNow < crudAtLastTry || lastUploaded > 0

/** Try heart rate again now: on progress at once, otherwise once the backoff of [attempt] has passed. */
fun hrTryNow(sinceLastTryMs: Long, attempt: Int, progressed: Boolean): Boolean = progressed || sinceLastTryMs >= hrRetryDelayMs(attempt)

/** Progress resets the backoff; a failed attempt moves it on. */
fun hrNextAttempt(attempt: Int, progressed: Boolean): Int = if (progressed) 0 else attempt + 1

enum class HoldEndStep { RELEASE_CONNECTION, KICK, STOP_SERVICE }

/** The connection first (a worker opens its own), the kick while the process is still foreground, then the stop. */
fun holdEndSteps(pending: Boolean): List<HoldEndStep> =
    if (pending) {
        listOf(HoldEndStep.RELEASE_CONNECTION, HoldEndStep.KICK, HoldEndStep.STOP_SERVICE)
    } else {
        listOf(HoldEndStep.RELEASE_CONNECTION, HoldEndStep.STOP_SERVICE)
    }

private const val TAG = "wger-wear"

/** The hold's wake lock tag. */
const val HOLD_LOCK_TAG = "wger-wear:hold"

/** The wake lock tag after each logged set. */
const val SET_UPLOAD_LOCK_TAG = "wger-wear:set-upload"

/** How long each end step of a hold, and its backlog read, may take before it is given up (rows stay queued). */
val HOLD_STEP_LIMIT: Duration = Duration.ofSeconds(10)

/** The hold's poll and the heart-rate child's ticker. */
private const val HOLD_TICK_MS = 1_000L

/** Elapsed realtime for the hold's log lines (Task 10 compares them with `/proc/uptime`). */
private fun logMs(): Long = SystemClock.elapsedRealtime()

/**
 * One bounded heart-rate upload now: only when [limitMs] > 0, the sync lock is free (a sync run or an
 * account switch holds it otherwise) and the account is still the one of [epoch]. Returns the rows
 * uploaded, 0 when it did not run or ran out of time.
 */
suspend fun uploadHrNow(g: Graph, epoch: Long, limitMs: Long): Int {
    if (limitMs <= 0 || !g.syncLock.tryLock()) return 0
    try {
        if (g.accountGate.epoch.value != epoch) return 0
        return withTimeoutOrNull(limitMs) { g.hrSink.upload(maxRows = HrSink.HR_PER_RUN) } ?: 0
    } finally {
        g.syncLock.unlock()
    }
}

/**
 * The end steps of a hold (or of a Finish without one), in [holdEndSteps] order, each guarded so one
 * failing step never skips the rest. [pending] is read by the caller (everything pending, not the scope).
 */
suspend fun runHoldEndSteps(g: Graph, token: Long, pending: Boolean, release: suspend () -> Unit) {
    for (step in holdEndSteps(pending)) {
        try {
            // Bounded: a step that hangs is given up (the rows stay queued) so the service still stops.
            val done = withTimeoutOrNull(g.holdStepLimit.toMillis()) {
                when (step) {
                    HoldEndStep.RELEASE_CONNECTION -> release()
                    HoldEndStep.KICK -> g.kicker.kick(KickFrom.HOLD_END)
                    HoldEndStep.STOP_SERVICE -> SessionService.stop(g.context, token)
                }
            }
            if (done == null) Log.w(TAG, "hold end step $step timed out")
        } catch (e: CancellationException) {
            // Only our own cancellation stops the steps (the no-hold Finish runs cancellable). Inside the
            // hold's NonCancellable finally a cancellation can only come from a step's callee (a timeout,
            // a cancelled future): a failed step like any other, so the stop and the release still run.
            if (!currentCoroutineContext().isActive) throw e
            Log.w(TAG, "hold end step $step failed: ${e.javaClass.simpleName}")
        } catch (e: Exception) {
            Log.w(TAG, "hold end step $step failed: ${e.javaClass.simpleName}")
        }
    }
}

/** Everything pending, for the end steps' kick; an unreadable backlog kicks (fail toward uploading). */
suspend fun pendingForEnd(g: Graph): Boolean = try {
    withTimeoutOrNull(g.holdStepLimit.toMillis()) { g.backlog.read().pending } ?: true.also { Log.w(TAG, "hold end backlog read timed out") }
} catch (e: CancellationException) {
    if (!currentCoroutineContext().isActive) throw e // see runHoldEndSteps
    Log.w(TAG, "hold end backlog read failed: ${e.javaClass.simpleName}")
    true
} catch (e: Exception) {
    Log.w(TAG, "hold end backlog read failed: ${e.javaClass.simpleName}")
    true
}

/**
 * Keeps the service of [token] (already foreground, its text already [HOLD_TEXT]) until [scope]'s rows
 * drain after [recorded] (the Finish-time heart-rate upload returned), the account changes, sign-in is
 * needed, or [hold] passes on the elapsed clock since [startMs]. The caller acquired [held] and read
 * [startMs] before changing the text; launch this with `CoroutineStart.ATOMIC` so its `finally` always runs.
 *
 * The poll loop (every second) only decides. The heart-rate retries run in a child with its own
 * ticker, reading the poll's latest value, so a slow attempt never delays a poll and an unchanged value
 * still wakes it. The one `finally` (non-cancellable) cancels and joins the child, then runs the end
 * steps ([runHoldEndSteps]), logs `hold end <REASON> at <ms>` and releases [held]: exactly once, whether
 * the loop decided, threw or was cancelled.
 */
suspend fun holdUntilDrained(
    g: Graph,
    scope: () -> BacklogScope,
    epoch: Long,
    token: Long,
    hold: Duration,
    held: Held,
    startMs: Long,
    recorded: CompletableDeferred<Unit>,
    release: suspend () -> Unit,
) {
    var reason: HoldEnd? = null
    val child = AtomicReference<Job?>(null)
    val latest = AtomicReference<ScopeWaiting?>(null)
    try {
        coroutineScope {
            child.set(launch { retryHeartRate(g, epoch, hold, startMs, recorded, latest) })
            while (reason == null) {
                delay(HOLD_TICK_MS)
                Log.i(TAG, "hold poll at ${logMs()}")
                try {
                    // Bounded by what is left of the hold: a read that hangs cannot keep the loop from its bound.
                    val left = (hold.toMillis() - (g.elapsed.elapsedMs() - startMs)).coerceAtLeast(1)
                    withTimeoutOrNull(left) { g.scopeWaiting(scope()) }?.let { latest.set(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "hold poll failed ${e.javaClass.simpleName}")
                }
                reason = holdEnd(
                    latest.get()?.total, recorded.isCompleted, g.elapsed.elapsedMs() - startMs,
                    epochChanged = g.accountGate.epoch.value != epoch, signedIn = g.signedIn, hold = hold,
                )
            }
            child.get()?.cancel()
        }
    } finally {
        withContext(NonCancellable) {
            try {
                child.get()?.cancelAndJoin()
                runHoldEndSteps(g, token, pendingForEnd(g), release)
                Log.i(TAG, "hold end ${reason ?: HoldEnd.ERROR} at ${logMs()}")
            } finally {
                held.release()
            }
        }
    }
}

/**
 * The hold's heart-rate retries: one attempt as soon as [recorded] completes (the attempt count stays 0),
 * then on its own 1 s ticker whenever heart-rate rows wait and [hrTryNow] says so. Each attempt is bounded
 * by [hrAttemptLimitMs]. Never throws except cancellation.
 */
private suspend fun retryHeartRate(
    g: Graph,
    epoch: Long,
    hold: Duration,
    startMs: Long,
    recorded: CompletableDeferred<Unit>,
    latest: AtomicReference<ScopeWaiting?>,
) {
    recorded.await()
    suspend fun attempt(): Int = try {
        uploadHrNow(g, epoch, hrAttemptLimitMs(g.elapsed.elapsedMs() - startMs, hold))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "hold heart-rate attempt failed: ${e.javaClass.simpleName}")
        0
    }
    // The CRUD count at the last attempt; unknown until a poll has read one.
    var crudAtLastTry: Long? = latest.get()?.crud
    var lastTryMs = g.elapsed.elapsedMs()
    var lastUploaded = attempt()
    var attempt = 0 // C4: the first attempt leaves it at 0, so the retries wait 5, 10, 20 ... s
    while (true) {
        delay(HOLD_TICK_MS)
        val w = latest.get()
        if (crudAtLastTry == null) crudAtLastTry = w?.crud
        if (w != null && w.hr <= 0) continue
        val crudBefore = crudAtLastTry ?: 0L
        val progressed = hrProgress(crudBefore, w?.crud ?: crudBefore, lastUploaded)
        if (!hrTryNow(g.elapsed.elapsedMs() - lastTryMs, attempt, progressed)) continue
        lastTryMs = g.elapsed.elapsedMs()
        lastUploaded = attempt()
        attempt = hrNextAttempt(attempt, progressed)
        crudAtLastTry = w?.crud ?: crudAtLastTry
    }
}
