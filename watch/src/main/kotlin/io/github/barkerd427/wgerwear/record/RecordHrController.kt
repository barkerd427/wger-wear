package io.github.barkerd427.wgerwear.record

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.R
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.record.RecordEvent
import io.github.barkerd427.wgerwear.core.record.RecordHooks
import io.github.barkerd427.wgerwear.core.record.RecordHrViewModel
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.record.TalkCopy
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import io.github.barkerd427.wgerwear.core.session.IDLE_AFTER
import io.github.barkerd427.wgerwear.core.session.IDLE_ANSWER
import io.github.barkerd427.wgerwear.core.sync.BacklogScope
import io.github.barkerd427.wgerwear.session.ExerciseProbe
import io.github.barkerd427.wgerwear.session.HOLD_LOCK_TAG
import io.github.barkerd427.wgerwear.session.HOLD_TEXT
import io.github.barkerd427.wgerwear.session.HOLD_WAKE_MARGIN
import io.github.barkerd427.wgerwear.session.HealthServicesHrSource
import io.github.barkerd427.wgerwear.session.HealthServicesProbe
import io.github.barkerd427.wgerwear.session.HrChoice
import io.github.barkerd427.wgerwear.session.HrPlan
import io.github.barkerd427.wgerwear.session.HrSource
import io.github.barkerd427.wgerwear.session.IdleNotification
import io.github.barkerd427.wgerwear.session.Ongoing
import io.github.barkerd427.wgerwear.session.SessionAlarms
import io.github.barkerd427.wgerwear.session.SessionReceiver
import io.github.barkerd427.wgerwear.session.SessionController
import io.github.barkerd427.wgerwear.session.SessionService
import io.github.barkerd427.wgerwear.session.TRACKED_OTHER_APP
import io.github.barkerd427.wgerwear.session.fgsPermitted
import io.github.barkerd427.wgerwear.session.hrPermitted
import io.github.barkerd427.wgerwear.session.holdUntilDrained
import io.github.barkerd427.wgerwear.session.pendingForEnd
import io.github.barkerd427.wgerwear.session.runHoldEndSteps
import io.github.barkerd427.wgerwear.session.hrPlan
import io.github.barkerd427.wgerwear.session.reconsiderChoice
import androidx.annotation.VisibleForTesting
import java.time.Duration
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The open talk-test recording: its view model and what the screen shows. */
class ActiveRecording(
    val vm: RecordHrViewModel,
    val copy: TalkCopy,
    /** Whether the recording uses the Health Services exercise (permission granted and not declined). */
    val useHr: Boolean,
    val epoch: Long,
) {
    internal val hrOnFlow = MutableStateFlow(useHr)

    /** False once heart rate is off: no permission, "Continue without heart rate", or the watch ended it. */
    val hrOn: StateFlow<Boolean> = hrOnFlow.asStateFlow()

    internal val hrAvailabilityFlow = MutableStateFlow(HrAvailability.UNKNOWN)

    /** What the heart-rate sensor reports; UNKNOWN until Health Services says. */
    val hrAvailability: StateFlow<HrAvailability> = hrAvailabilityFlow.asStateFlow()
}

sealed interface RecordOpen {
    data class Opened(val recording: ActiveRecording) : RecordOpen

    /** Another app is recording an exercise: ask (the session's takeover question), then `open(choice)`. */
    data object OtherAppExercise : RecordOpen

    /** A workout session is running: one Health Services exercise at a time. */
    data object Busy : RecordOpen

    /** Fix M2: not signed in (or the token store not read yet): nothing is recorded without an account. */
    data object SignedOut : RecordOpen
}

/**
 * The talk-test recording's side effects (Task 10, decision 13), built from the session's pieces:
 * the Health Services exercise (WALK, through [HrSource]) feeding the view model, the takeover question
 * (`hrPlan`, never taking over another app's exercise silently), "Heart rate off" without the
 * permission, the `health` foreground [SessionService] with an ongoing activity, the wake-up alarm on
 * the elapsed clock ([SessionAlarms] with its own request code), the idle prompt notification, and a
 * vibration at every stage end.
 *
 * A session and a recording never run together ([io.github.barkerd427.wgerwear.session.SessionController.exclusive]),
 * and `SessionController.reconcile` counts a live recording, so it never ends the recording's exercise.
 * The stage end needs seconds, so a partial wake lock is held while recording, bounded by the idle end.
 * Account switches: the view model writes through `Graph.accountGate` and ends itself on a new epoch.
 */
class RecordHrController(
    private val context: Context,
    private val g: Graph,
    private val hrSourceFactory: (Context) -> HrSource = ::HealthServicesHrSource,
    private val probe: ExerciseProbe = HealthServicesProbe(context),
    private val granted: (String) -> Boolean = SessionController.permissionCheck(context),
) {
    private val _active = MutableStateFlow<ActiveRecording?>(null)
    val active: StateFlow<ActiveRecording?> = _active.asStateFlow()

    private var hrSource: HrSource? = null
    private var hrJob: Job? = null
    private var endJob: Job? = null
    private var eventsJob: Job? = null
    private var stateJob: Job? = null
    private val alarms = SessionAlarms(context, requestCode = 5, action = SessionReceiver.ACTION_RECORD_TICK)
    private var wakeLock: PowerManager.WakeLock? = null

    private val _holding = MutableStateFlow(false)

    /** True while the hold after Stop keeps the service for the recording's heart rate to upload. */
    val holding: StateFlow<Boolean> = _holding.asStateFlow()

    @Volatile private var holdScope: BacklogScope? = null

    /** Counts holds; only the latest one's end clears [holding] (an older hold ending never does). Guarded by itself. */
    private val holdSerial = AtomicLong()
    private val holdJobs = CopyOnWriteArraySet<Job>()

    /** A recording is running (recording or on its idle prompt). */
    fun live(): Boolean = _active.value?.vm?.isLive() == true

    /** Opens the recording (or returns the running one). [choice] answers [RecordOpen.OtherAppExercise]. */
    suspend fun open(choice: HrChoice? = null): RecordOpen = g.sessions.exclusive {
        _active.value?.let { if (it.vm.isLive()) return@exclusive RecordOpen.Opened(it) }
        if (!g.tokenManager.ready.value || !g.signedIn) return@exclusive RecordOpen.SignedOut
        if (g.sessions.live()) return@exclusive RecordOpen.Busy
        _active.value?.vm?.close()
        g.sessions.reconcile()
        val permitted = hrPermitted(Build.VERSION.SDK_INT, granted)
        val otherApp = permitted && choice != HrChoice.TAKE_OVER &&
            runCatching { probe.trackedStatus() == TRACKED_OTHER_APP }.getOrDefault(false)
        val plan = hrPlan(otherApp, permitted, reconsiderChoice(choice, otherApp))
        if (plan == HrPlan.ASK) return@exclusive RecordOpen.OtherAppExercise
        val copy = talkCopy(context.resources)
        val vm = RecordHrViewModel(
            sink = g.hrSink, clock = g.clock, copy = copy,
            gate = g.accountGate, syncLock = g.syncLock, scope = g.scope, elapsed = g.elapsed, hooks = Hooks(),
        )
        val rec = ActiveRecording(vm, copy, useHr = plan == HrPlan.START, epoch = g.accountGate.epoch.value)
        _active.value = rec
        g.noticeHooks.disarm()
        eventsJob?.cancel()
        eventsJob = g.scope.launch {
            vm.events.collect {
                vibrate(it)
                rearm(vm)
            }
        }
        stateJob?.cancel()
        stateJob = g.scope.launch { vm.state.collect { onState(vm, it) } }
        vm.begin()
        RecordOpen.Opened(rec)
    }

    /** The screen was left: forget a recording that is over. */
    fun close() {
        val a = _active.value ?: return
        if (a.vm.isLive()) return
        _active.value = null
        a.vm.close()
        eventsJob?.cancel()
        stateJob?.cancel()
        quiet()
    }

    private inner class Hooks : RecordHooks {
        /** This recording's owner token of [SessionService] (0: never started). */
        @Volatile private var token = 0L

        /** The recording's start (wall clock, as `hr_buffer.t`): its hold waits only on rows from then. */
        @Volatile private var startedAtMs = 0L

        /** Completed once the end's heart-rate upload returned. */
        @Volatile private var recorded: CompletableDeferred<Unit>? = null

        override suspend fun onStarted() {
            val rec = _active.value ?: return
            startedAtMs = g.clock.millis()
            if (fgsPermitted(Build.VERSION.SDK_INT, granted)) {
                token = SessionService.start(
                    context,
                    Ongoing(context.getString(R.string.record_title), g.elapsed.elapsedMs(), context.getString(R.string.record_ongoing)),
                )
            }
            if (rec.useHr) {
                // Fix M4: everything that starts heart rate is inside the try; a failure ends the
                // recording cleanly ("Heart rate off"), never leaving a live recording without a screen.
                try {
                    val src = hrSourceFactory(context)
                    hrSource = src
                    hrJob = g.scope.launch {
                        val sensor = launch { src.availability.collect { rec.hrAvailabilityFlow.value = it } }
                        try {
                            src.samples.collect { rec.vm.add(it) }
                        } finally {
                            sensor.cancel()
                        }
                    }
                    endJob = g.scope.launch {
                        src.systemEnded.first()
                        rec.hrOnFlow.value = false
                        g.scope.launch { rec.vm.endedByWatch() }
                    }
                    src.start(ExerciseKind.WALK)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "talk test: heart rate unavailable: ${e.javaClass.simpleName}")
                    rec.hrOnFlow.value = false
                    // A new coroutine: begin() still holds the view model's lock.
                    g.scope.launch { rec.vm.endWithoutHeartRate() }
                }
            }
            // The recording may have ended (account change, Stop) while the exercise was starting.
            if (!rec.vm.isLive() || g.accountGate.epoch.value != rec.epoch) {
                stopHr()
                SessionService.stop(context, token)
            }
        }

        /**
         * The hold starts here (lock, then text), before the exercise stops: the view model bounds this
         * hook, and that bound cancels only [stopHr], never the hold, which runs on the app scope.
         */
        @OptIn(DelicateCoroutinesApi::class) // ATOMIC: the body, and so its finally, always runs
        override suspend fun onStopping() {
            // First: the upload notice may post once this stop's hold ends (and not before it started).
            val noticeSerial = g.noticeHooks.arm()
            val epoch = _active.value?.epoch ?: g.accountGate.epoch.value
            if (SessionService.isForeground(token)) {
                val holdFor = g.uploadHold
                val held = g.wakeLocks.acquire(HOLD_LOCK_TAG, holdFor.plus(HOLD_WAKE_MARGIN).toMillis())
                val startMs = g.elapsed.elapsedMs()
                SessionService.update(context, token, HOLD_TEXT)
                val done = CompletableDeferred<Unit>()
                recorded = done
                val scope = BacklogScope.Recording(RecordHrViewModel.KIND, startedAtMs)
                holdScope = scope
                val serial = synchronized(holdSerial) {
                    _holding.value = true
                    holdSerial.incrementAndGet()
                }
                val owner = token
                g.scope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        holdUntilDrained(g, { scope }, epoch, owner, holdFor, held, startMs, done) {}
                    } finally {
                        synchronized(holdSerial) { if (holdSerial.get() == serial) _holding.value = false }
                        g.noticeHooks.holdEnded(noticeSerial)
                    }
                }.also { job ->
                    holdJobs += job
                    job.invokeOnCompletion { holdJobs -= job }
                }
            } else {
                // No foreground service, no hold: the end steps at once (a kick when anything is pending).
                runHoldEndSteps(g, token, pendingForEnd(g)) {}
                g.noticeHooks.holdEnded(noticeSerial)
            }
            stopHr()
        }

        override fun afterHeartRateRecorded() {
            recorded?.complete(Unit)
        }

        override fun onEnded() {
            g.scope.launch { stopHr() }
            SessionService.stop(context, token)
        }
    }

    /** The latest hold's scope (tests). */
    @VisibleForTesting
    fun holdScope(): BacklogScope? = holdScope

    /** Cancels every running hold and waits for its end steps (tests: no hold outlives a test). */
    @VisibleForTesting
    suspend fun cancelHoldForTest() {
        for (job in holdJobs) job.cancelAndJoin()
    }

    private fun onState(vm: RecordHrViewModel, s: RecordState) {
        when (s) {
            is RecordState.Recording -> {
                IdleNotification.cancel(context)
                holdWakeLock()
                rearm(vm)
            }
            is RecordState.IdlePrompt -> {
                IdleNotification.show(
                    context,
                    context.getString(R.string.record_still),
                    context.getString(R.string.record_idle_text),
                    context.getString(R.string.record_continue) to SessionReceiver.ACTION_RECORD_CONTINUE,
                    context.getString(R.string.record_stop) to SessionReceiver.ACTION_RECORD_STOP,
                )
                rearm(vm)
            }
            RecordState.Idle -> Unit
            else -> quiet()
        }
    }

    private fun rearm(vm: RecordHrViewModel) {
        val deadline = vm.nextDeadlineMs()
        if (deadline == null) {
            alarms.cancel()
        } else {
            alarms.arm(SystemClock.elapsedRealtime() + (deadline - g.elapsed.elapsedMs()).coerceAtLeast(0))
        }
    }

    /** Stage ends need seconds: a partial wake lock while recording, bounded by the idle end (re-held on Continue). */
    private fun holdWakeLock() {
        releaseWakeLock()
        wakeLock = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wger-wear:talk-test")
            ?.apply { acquire(WAKE_LOCK_MAX.toMillis()) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun quiet() {
        alarms.cancel()
        IdleNotification.cancel(context)
        releaseWakeLock()
    }

    /** The wake-up alarm fired. */
    suspend fun onTick() {
        val a = _active.value ?: return
        a.vm.tick()
        if (a.vm.isLive()) rearm(a.vm)
    }

    /** Continue / Stop from the idle notification. */
    suspend fun onIdleAction(continueRecording: Boolean) {
        val vm = _active.value?.vm ?: return
        if (vm.state.value !is RecordState.IdlePrompt) return
        if (continueRecording) vm.continueRecording() else vm.stop()
    }

    /**
     * Fix I1: stop the source FIRST (it delivers Health Services' final batch, then completes its
     * sample flow); the collector drains everything into the view model, which still accepts samples
     * until its flush; only then (or after `SessionController.DRAIN_LIMIT`) is the collector cancelled.
     * W-6: the stop is bounded (`SessionController.STOP_LIMIT`).
     */
    private suspend fun stopHr() =
        SessionController.stopSource(hrSource.also { hrSource = null }, hrJob.also { hrJob = null }, endJob.also { endJob = null })

    private fun vibrate(e: RecordEvent) {
        val v = context.getSystemService(Vibrator::class.java) ?: return
        val effect = when (e) {
            // A stage end: two short pulses, unlike the single long idle buzz.
            is RecordEvent.StageOver -> VibrationEffect.createWaveform(longArrayOf(0, 250, 150, 250), -1)
            else -> VibrationEffect.createOneShot(600, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        runCatching { v.vibrate(effect) }
    }

    companion object {
        private const val TAG = "wger-wear"
        val WAKE_LOCK_MAX: Duration = IDLE_AFTER.plus(IDLE_ANSWER).plusMinutes(2)
    }
}
