package io.github.barkerd427.wgerwear.session

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.core.model.kindFor
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.SessionEvent
import io.github.barkerd427.wgerwear.core.session.SessionHooks
import io.github.barkerd427.wgerwear.core.session.SessionHr
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.SessionViewModel
import io.github.barkerd427.wgerwear.core.session.isTerminal
import io.github.barkerd427.wgerwear.core.session.restTimer
import io.github.barkerd427.wgerwear.core.sync.BacklogScope
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.work.KickFrom
import java.time.Duration
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One open session: its view model, HR pipeline and what the screens and the ongoing activity show. */
class ActiveSession(
    val vm: SessionViewModel,
    val hr: SessionHr,
    val names: Map<Long, String>,
    val label: String,
    val kind: ExerciseKind,
    /** Start of the session on the elapsed clock (the ongoing activity's stopwatch); updated when it starts. */
    @Volatile var startedElapsedMs: Long,
    /** Whether the session uses the Health Services exercise (permission granted and not declined). */
    val useHr: Boolean,
    /** The account epoch the session belongs to. */
    val epoch: Long,
) {
    /** The upload queue's highest id when the session began: its hold waits only on entries above it. */
    @Volatile var crudAfter: Long = 0L
        internal set

    internal val hrOnFlow = MutableStateFlow(useHr)

    /** False once heart rate is off: no permission, "Continue without heart rate", or the watch ended it. */
    val hrOn: StateFlow<Boolean> = hrOnFlow.asStateFlow()

    internal val hrAvailabilityFlow = MutableStateFlow(HrAvailability.UNKNOWN)

    /** What the heart-rate sensor reports; UNKNOWN until Health Services says. */
    val hrAvailability: StateFlow<HrAvailability> = hrAvailabilityFlow.asStateFlow()
}

/**
 * What Finish left, for the end screen: whether the hold keeps the service ([holding]), and the refusal
 * counts read once at Finish, before the hold (the screen shows the refusals since).
 */
data class FinishState(
    val holding: Boolean,
    val rejectedAtFinish: Long,
    val hrRefusedAtFinish: Long,
    /** False until the Finish-time heart-rate step returned (the last bucket is queued then); true at once when heart rate is off. */
    val hrRecorded: Boolean = true,
    /** Tells one Finish from the next (the hold and the heart-rate step update only their own). */
    val serial: Long = 0,
)

/** The state at Finish: the refusal baselines, and heart rate pending when the session used it. */
fun finishStateAt(holding: Boolean, baseline: UploadBacklog?, useHr: Boolean, serial: Long): FinishState =
    FinishState(holding, baseline?.rejected ?: 0L, baseline?.hrRefused ?: 0L, hrRecorded = !useHr, serial = serial)

/** States after which nothing more happens in a session. */
fun SessionState.isOver(): Boolean = isTerminal()

sealed interface OpenResult {
    data class Opened(val session: ActiveSession) : OpenResult

    /** Today has no workout (rest day, no plan, signed out). */
    data object NothingToday : OpenResult

    /** Another app is recording an exercise: ask, then call `open(choice)` (fix I3). */
    data object OtherAppExercise : OpenResult

    /** The talk-test recording runs (Task 10): one Health Services exercise at a time. */
    data object Busy : OpenResult
}

/**
 * Owns the app's (at most one) session and its side effects, as [SessionHooks]: the PowerSync
 * connection while the session runs (`connectWatch`), the Health Services exercise feeding [SessionHr],
 * the foreground [SessionService] with its ongoing activity, and the vibration when a rest ends or the
 * idle prompt appears.
 *
 * Uploads (Task 6): each logged set uploads heart rate under a short wake lock until its queue entries
 * left. After Finish the service is kept, never restarted, under the hold's wake lock until the
 * workout's rows drain or [Graph.uploadHold] passes ([holdUntilDrained]); then the connection is
 * released, an upload is kicked when anything is pending, and the service stops. A service that never
 * went foreground cannot hold: Finish runs those end steps at once.
 *
 * - Start is idempotent (M6): `open` runs under a mutex and returns the running session.
 * - Another app's exercise is never taken over without the user's choice (I3).
 * - Our own leftover exercise (crash, kill) is ended when no session is live (I2), here, on app
 *   start and when the service is started without a session; an exercise ended by the system closes
 *   the session cleanly; a session that ended while its exercise was starting tears it down again.
 * - Without the heart-rate permission the session runs with "Heart rate off"; without any
 *   foreground-service prerequisite permission no service is started (M5).
 *
 * Account switches: every write of the session goes through `Graph.accountGate` (see `AccountGate`),
 * and `Graph.signedIn` / `signOut` / `resetSignIn` end the session before their clear runs.
 */
class SessionController(
    private val context: Context,
    private val g: Graph,
    private val hrSourceFactory: (Context) -> HrSource = ::HealthServicesHrSource,
    private val probe: ExerciseProbe = HealthServicesProbe(context),
    /** Test seam: whether a runtime permission is granted. */
    private val granted: (String) -> Boolean = permissionCheck(context),
    /** Test seam: false keeps the session from connecting PowerSync. */
    private val connect: Boolean = true,
) {
    private val _active = MutableStateFlow<ActiveSession?>(null)
    val active: StateFlow<ActiveSession?> = _active.asStateFlow()

    /** While true, [io.github.barkerd427.wgerwear.work.SyncWorker] leaves the PowerSync connection open. */
    @Volatile var holdsConnection = false
        private set

    private val _finish = MutableStateFlow<FinishState?>(null)
    private val finishSerial = AtomicLong()

    /** Set at Finish, `holding = false` when the hold ends (at once without one), null when a new session starts. */
    val finish: StateFlow<FinishState?> = _finish.asStateFlow()

    /** The latest hold's scope; a session opened while it runs sets its cut-off ([RunningHold.crudUpTo]). */
    @Volatile private var hold: RunningHold? = null
    private val holdJobs = CopyOnWriteArraySet<Job>()

    private val opening = Mutex()
    private var hrSource: HrSource? = null
    private var hrJob: Job? = null
    private var endJob: Job? = null
    private var eventsJob: Job? = null
    private var stateJob: Job? = null
    private val alarms = SessionAlarms(context)
    private var restLock: Held? = null
    @Volatile private var generation = 0

    /** A session is open and not over. */
    fun live(): Boolean = _active.value?.vm?.state?.value?.let { !it.isOver() } == true

    /** Whether the other user of our exercise (the talk-test recorder, Task 10) is live; set by `Graph`. */
    @Volatile var otherLive: () -> Boolean = { false }

    /** Fix I2: ends our leftover exercise when neither a session nor a recording is live (app start, service start). */
    suspend fun reconcile() = endLeftoverExercise(probe, live() || otherLive())

    /**
     * Runs [block] under the lock `open` holds, so a session and the talk-test recording (Task 10),
     * which share the one Health Services exercise, are never opened at the same time.
     */
    suspend fun <T> exclusive(block: suspend () -> T): T = opening.withLock { block() }

    /**
     * Opens today's workout (or returns the session already open). [choice] answers
     * [OpenResult.OtherAppExercise].
     */
    suspend fun open(choice: HrChoice? = null): OpenResult = opening.withLock {
        _active.value?.let { if (!it.vm.state.value.isOver()) return@withLock OpenResult.Opened(it) }
        if (otherLive()) return@withLock OpenResult.Busy
        _active.value?.vm?.close()
        reconcile()
        val view = g.todayReader.read()
        val day = (view.today as? Today.Workout)?.day ?: return@withLock OpenResult.NothingToday
        val sdk = Build.VERSION.SDK_INT
        val permitted = hrPermitted(sdk, granted)
        val otherApp = permitted && choice != HrChoice.TAKE_OVER &&
            runCatching { probe.trackedStatus() == TRACKED_OTHER_APP }.getOrDefault(false)
        // R4: "Continue without heart rate" is re-checked once: if the other exercise has ended, HR starts.
        val plan = hrPlan(otherApp, permitted, reconsiderChoice(choice, otherApp))
        if (plan == HrPlan.ASK) return@withLock OpenResult.OtherAppExercise
        val names = day.entries.associate { it.exerciseId to (g.routineCache.exerciseName(it.exerciseId) ?: "") }
        val kind = kindFor(day, names)
        val epoch = g.accountGate.epoch.value
        // Read before anything is set up (a failed read leaves no half-open session). Nothing of this
        // session is queued before vm.begin, and the opening lock keeps any other session out.
        val crudAfter = g.backlog.crudMark()
        val hr = SessionHr(g.hrSink, g.accountGate, epoch, g.syncLock)
        val vm = SessionViewModel(
            store = g.gymStore, hr = hr, clock = g.clock, gate = g.accountGate, scope = g.scope, elapsed = g.elapsed,
            hooks = Hooks(),
        )
        val active = ActiveSession(vm, hr, names, day.label, kind, g.elapsed.elapsedMs(), useHr = plan == HrPlan.START, epoch = epoch)
        _active.value = active
        eventsJob?.cancel()
        eventsJob = g.scope.launch {
            vm.events.collect {
                vibrate()
                rearm(vm) // the second buzz moves the next deadline
            }
        }
        stateJob?.cancel()
        stateJob = g.scope.launch { vm.state.collect { onState(active, it) } }
        _finish.value = null
        g.noticeHooks.disarm()
        active.crudAfter = crudAfter
        // A previous session's hold still running waits only on rows queued before this session's.
        // Set on the latest hold whatever its state: an ended hold never reads it, and a hold whose job is
        // not assigned yet (Finish in progress) must not miss it.
        hold?.crudUpTo = crudAfter
        vm.begin(day, kind)
        OpenResult.Opened(active)
    }

    /** The session screen was left: forget a session that is over (or never started), releasing it (M7). */
    fun close() {
        val a = _active.value ?: return
        val s = a.vm.state.value
        if (s.isOver() || s == SessionState.Idle) {
            _active.value = null
            a.vm.close()
            eventsJob?.cancel()
            stateJob?.cancel()
            quiet()
        }
    }

    private inner class Hooks : SessionHooks {
        /** This session's owner token of [SessionService] (0: never started). */
        @Volatile private var token = 0L

        /** This session's [FinishState] once Finish ran. */
        @Volatile private var finished: FinishState? = null

        /** Completed once the Finish-time heart-rate upload returned (the hold may then end as drained). */
        @Volatile private var recorded: CompletableDeferred<Unit>? = null

        override suspend fun onStarted(sessionId: String, kind: ExerciseKind) {
            val active = _active.value ?: return
            generation++
            active.startedElapsedMs = g.elapsed.elapsedMs()
            if (connect) {
                holdsConnection = true
                g.scope.launch {
                    try {
                        g.accountGate.ifCurrent(active.epoch) { g.connectSync() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.i(TAG, "session connect failed: ${e.javaClass.simpleName}; logs stay queued")
                    }
                }
            }
            if (fgsPermitted(Build.VERSION.SDK_INT, granted)) token = SessionService.start(context, active)
            if (active.useHr) {
                val src = hrSourceFactory(context)
                hrSource = src
                hrJob = g.scope.launch {
                    val sensor = launch { src.availability.collect { active.hrAvailabilityFlow.value = it } }
                    try {
                        src.samples.collect { active.hr.add(it) }
                    } finally {
                        sensor.cancel()
                    }
                }
                endJob = g.scope.launch {
                    src.systemEnded.first()
                    active.hrOnFlow.value = false
                    // A new coroutine: finishing stops this source and cancels this job.
                    g.scope.launch { active.vm.endedByWatch() }
                }
                try {
                    src.start(kind)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // No permission or no Health Services: the session still logs, without heart rate.
                    Log.w(TAG, "heart rate unavailable: ${e.javaClass.simpleName}")
                    active.hrOnFlow.value = false
                }
            }
            // Fix I2 race: the session may have ended (account change) while its exercise was starting.
            if (active.vm.state.value.isOver() || g.accountGate.epoch.value != active.epoch) {
                stopHr()
                SessionService.stop(context, token)
                holdsConnection = false
            }
        }

        override fun onQueued(sessionId: String) {
            g.scope.launch { g.kicker.kick(KickFrom.USER) }
            val epoch = _active.value?.epoch ?: return
            uploadAfterSet(epoch)
        }

        @OptIn(DelicateCoroutinesApi::class) // ATOMIC: the body, and so its finally, always runs
        override suspend fun onFinished(sessionId: String) {
            // First: the upload notice may post once this finish's hold ends (and not before it started).
            val noticeSerial = g.noticeHooks.arm()
            val active = _active.value
            val epoch = active?.epoch ?: g.accountGate.epoch.value
            val gen = generation
            // (1) The refusal baseline, before the hold and before the Finish-time heart-rate upload.
            val baseline = try {
                g.backlog.read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "finish backlog read failed: ${e.javaClass.simpleName}")
                null
            }
            val foreground = SessionService.isForeground(token)
            val state = finishStateAt(foreground, baseline, useHr = active?.useHr == true, serial = finishSerial.incrementAndGet())
            finished = state
            _finish.value = state
            if (foreground) {
                // (2) The lock before the text, the text before the exercise stops.
                val holdFor = g.uploadHold
                val held = g.wakeLocks.acquire(HOLD_LOCK_TAG, holdFor.plus(HOLD_WAKE_MARGIN).toMillis())
                val startMs = g.elapsed.elapsedMs()
                SessionService.update(context, token, HOLD_TEXT)
                val done = CompletableDeferred<Unit>()
                recorded = done
                val running = RunningHold(sessionId, active?.crudAfter ?: 0L)
                hold = running
                val owner = token
                running.job = g.scope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        holdUntilDrained(g, { running.scope() }, epoch, owner, holdFor, held, startMs, done) { releaseConnection(gen) }
                    } finally {
                        _finish.update { if (it?.serial == state.serial) it.copy(holding = false) else it }
                        g.noticeHooks.holdEnded(noticeSerial)
                    }
                }.also { job ->
                    holdJobs += job
                    job.invokeOnCompletion { holdJobs -= job }
                }
            } else {
                // (3) No foreground service, no hold: the end steps at once, with no lock.
                runHoldEndSteps(g, token, pendingForEnd(g)) { releaseConnection(gen) }
                g.noticeHooks.holdEnded(noticeSerial)
            }
            // (4) A persisted job, in case the process dies during the hold.
            g.scope.launch { g.kicker.kick(KickFrom.USER) }
            // (5) Bounded (W-6): a stop that never returns cannot leave the service up without a hold to end it.
            stopHr()
        }

        override fun afterHeartRateRecorded(sessionId: String) {
            // The last bucket is queued now (or there is none): the end screen may tell "Everything uploaded".
            finished?.let { mine -> _finish.update { if (it?.serial == mine.serial) it.copy(hrRecorded = true) else it } }
            recorded?.complete(Unit)
        }

        override fun onEnded() {
            g.scope.launch { stopHr() }
            SessionService.stop(context, token)
            holdsConnection = false
        }
    }

    /** One hold's scope: the session's own queue entries up to the next session's start, and its heart rate. */
    private class RunningHold(val sessionId: String, val crudAfter: Long) {
        @Volatile var crudUpTo: Long = Long.MAX_VALUE
        @Volatile var job: Job? = null

        fun scope(): BacklogScope = BacklogScope.Workout(sessionId, crudAfter, crudUpTo)
    }

    /**
     * After a logged set: heart rate uploads now (bounded), and a short wake lock is held until it returned
     * and the set's queue entries left (or no connection is held), at most [Graph.setUploadLock].
     */
    @OptIn(DelicateCoroutinesApi::class) // ATOMIC: the body, and so its finally, always runs
    private fun uploadAfterSet(epoch: Long) {
        g.scope.launch(start = CoroutineStart.ATOMIC) {
            val bound = g.setUploadLock.toMillis()
            val held = g.wakeLocks.acquire(SET_UPLOAD_LOCK_TAG, bound)
            try {
                val began = g.elapsed.elapsedMs()
                withTimeoutOrNull(bound) {
                    val mark = g.backlog.crudMark() // every entry of this set is at or below it
                    uploadHrNow(g, epoch, HR_IN_SESSION_LIMIT.toMillis())
                    while (holdsConnection && g.backlog.crudLeftUpTo(mark) > 0 && g.elapsed.elapsedMs() - began < bound) delay(500)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "set upload failed: ${e.javaClass.simpleName}")
            } finally {
                held.release()
            }
        }
    }

    /** The session of [gen] lets its connection go; a newer session's connection is left alone. */
    private suspend fun releaseConnection(gen: Int) {
        if (gen != generation) return
        holdsConnection = false
        if (connect) g.db.disconnect()
    }

    /** The latest hold's scope (tests). */
    @VisibleForTesting
    fun holdScope(): BacklogScope? = hold?.scope()

    /** Cancels every running hold and waits for its end steps (tests: no hold outlives a test). */
    @VisibleForTesting
    suspend fun cancelHoldForTest() {
        for (job in holdJobs) job.cancelAndJoin()
    }

    /** Fix R3/R5: the wake-up alarm, the idle notification and the rest wake lock follow the state. */
    private fun onState(active: ActiveSession, s: SessionState) {
        if (s.isOver()) {
            quiet()
            return
        }
        rearm(active.vm)
        if (s is SessionState.IdlePrompt) IdleNotification.show(context) else IdleNotification.cancel(context)
        s.restTimer()?.let(::holdForRest) ?: releaseRestLock()
    }

    private fun rearm(vm: SessionViewModel) {
        val deadline = vm.nextDeadlineMs()
        if (deadline == null) {
            alarms.cancel()
        } else {
            // The view model's clock may be offset (tests); the alarm runs on elapsedRealtime.
            alarms.arm(SystemClock.elapsedRealtime() + (deadline - g.elapsed.elapsedMs()).coerceAtLeast(0))
        }
    }

    /**
     * The rest end needs seconds, not Doze minutes: a partial wake lock for the rest's length, while the rest runs
     * (the rest face, or an edit over it).
     */
    private fun holdForRest(timer: RestTimer) {
        releaseRestLock()
        val ms = (timer.endsAtElapsedMs - g.elapsed.elapsedMs()).coerceAtLeast(0) + 15_000
        restLock = g.wakeLocks.acquire("wger-wear:rest", ms)
    }

    private fun releaseRestLock() {
        restLock?.release()
        restLock = null
    }

    private fun quiet() {
        alarms.cancel()
        IdleNotification.cancel(context)
        releaseRestLock()
    }

    /** The wake-up alarm fired. */
    suspend fun onTick() {
        val a = _active.value ?: return
        a.vm.tick()
        if (!a.vm.state.value.isOver()) rearm(a.vm)
    }

    /** Continue / Finish from the idle notification. */
    suspend fun onIdleAction(continueSession: Boolean) {
        val vm = _active.value?.vm ?: return
        if (vm.state.value !is SessionState.IdlePrompt) return
        if (continueSession) vm.continueSession() else vm.finish()
    }

    /**
     * Fix I1 (Task 10 review): the source is stopped FIRST; it delivers Health Services' final batch and
     * then completes its sample flow, which the collector drains into the session's HR before it ends.
     * Only then (or after [DRAIN_LIMIT]) are the collector and the end watcher cancelled. W-6: the stop
     * itself is bounded by [STOP_LIMIT], so a Health Services call that never completes cannot hold
     * Finish or the HR flush.
     */
    private suspend fun stopHr() = stopSource(hrSource.also { hrSource = null }, hrJob.also { hrJob = null }, endJob.also { endJob = null })

    private fun vibrate() {
        val v = context.getSystemService(Vibrator::class.java) ?: return
        runCatching { v.vibrate(VibrationEffect.createOneShot(600, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    companion object {
        private const val TAG = "wger-wear"

        /**
         * W-6: how long Stop / Finish wait for the exercise to stop (`endExercise`, its final update,
         * `clearUpdateCallback`). [STOP_LIMIT] + [DRAIN_LIMIT] stays under the recording's own bound
         * (`RecordHrViewModel` `STOP_LIMIT_MS`), so the drain is never cut short from outside.
         */
        val STOP_LIMIT: Duration = Duration.ofSeconds(8)

        /**
         * Stops [src] (bounded by [STOP_LIMIT]), lets [collector] drain what it still delivers (bounded by
         * [DRAIN_LIMIT]), and always cancels [collector] and [endWatcher], also when the caller is
         * cancelled. Shared by the session and the talk-test recording. Never throws except cancellation.
         */
        suspend fun stopSource(src: HrSource?, collector: Job?, endWatcher: Job?) {
            endWatcher?.cancel()
            try {
                if (src != null) {
                    val stopped = try {
                        withTimeoutOrNull(STOP_LIMIT.toMillis()) { src.stop() } != null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "stopping heart rate failed: ${e.javaClass.simpleName}")
                        true
                    }
                    if (!stopped) Log.w(TAG, "heart rate stop did not finish within ${STOP_LIMIT.seconds} s")
                }
                if (collector != null) withTimeoutOrNull(DRAIN_LIMIT.toMillis()) { collector.join() }
            } finally {
                collector?.cancel()
            }
        }

        /** How long Stop / Finish wait for the heart-rate source's last samples to be stored. */
        val DRAIN_LIMIT: Duration = Duration.ofSeconds(5)

        fun permissionCheck(context: Context): (String) -> Boolean =
            { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }
}
