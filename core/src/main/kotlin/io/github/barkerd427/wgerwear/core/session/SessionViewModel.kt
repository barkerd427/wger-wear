package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import io.github.barkerd427.wgerwear.core.sync.ENDED_IDLE
import io.github.barkerd427.wgerwear.core.sync.GymStore
import io.github.barkerd427.wgerwear.core.sync.LogRow
import io.github.barkerd427.wgerwear.core.sync.LogUpdate
import io.github.barkerd427.wgerwear.core.sync.Step
import io.github.barkerd427.wgerwear.core.sync.currentStep
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An adjuster row of the set face (the crown adjusts the selected one). */
enum class Field { REPS, WEIGHT, RIR }

sealed interface SessionState {
    data object Idle : SessionState

    /** The strength flow: which face the current position shows, and the whole [workout]. */
    sealed interface Strength : SessionState {
        val workout: Workout
    }

    /** The current exercise's set face: set [step], [reps], [weight] and [rir] as Log writes them. */
    data class Set(override val workout: Workout) : Strength {
        private val page: ExercisePage get() = workout.pages[workout.current]
        val step: Step get() = page.let { Step(it.entry, it.setIndex, it.sets) }
        val reps: Double? get() = page.reps
        val weight: Double? get() = page.weight
        val rir: Double? get() = page.rir
    }

    /** The current exercise is done and no rest runs: its finished face. */
    data class ExerciseDone(override val workout: Workout) : Strength

    /**
     * A rest runs (every page shows the rest face) until [endsAtElapsedMs] (elapsed clock). [defaulted]:
     * the plan gave no rest, so 90 s (spec §7.10).
     */
    data class Rest(override val workout: Workout) : Strength {
        private val timer: RestTimer get() = checkNotNull(workout.rest)
        val endsAtElapsedMs: Long get() = timer.endsAtElapsedMs
        val seconds: Int get() = timer.seconds
        val defaulted: Boolean get() = timer.defaulted
    }

    /** A logged set is being corrected ([edit]); a running rest keeps running under it. */
    data class EditSet(override val workout: Workout) : Strength {
        val edit: SetEdit get() = checkNotNull(workout.edit)
    }

    /** The wearer is on the All-done page (every set logged, on either device): Finish or Add set; nothing ends by itself. */
    data class AllDone(override val workout: Workout) : Strength

    /** A cardio or mobility day: elapsed time from [startedAtElapsedMs], live bpm, the entry comment verbatim. */
    data class Timed(val kind: ExerciseKind, val plannedMinutes: Int?, val zoneText: String, val startedAtElapsedMs: Long) : SessionState

    /** No activity for a while: "Continue" goes back to [resume]; no answer in 5 minutes ends the session. */
    data class IdlePrompt(val resume: SessionState) : SessionState

    /** Today's session is already finished: shown read-only, nothing is started or written. */
    data object DoneToday : SessionState

    /** [note]: why the session ended when it was not the user's "Finish" (idle end, the watch ended it). */
    data class Finished(val note: String? = null) : SessionState

    /** Another account signed in, or the user signed out: the session ended without further writes. */
    data object Ended : SessionState
}

sealed interface SessionEvent {
    /** The rest timer ran out (the watch vibrates). */
    data object RestOver : SessionEvent

    /** The idle prompt appeared (the watch vibrates). */
    data object IdlePrompt : SessionEvent

    /** One minute before the idle prompt ends the session (a second buzz, fix R5). */
    data object IdleFinalWarning : SessionEvent
}

/** Lifecycle callbacks for the app (foreground service, Health Services, PowerSync connection). */
interface SessionHooks {
    /** A session row exists (started or joined) and runs: connect, start the exercise and HR. */
    suspend fun onStarted(sessionId: String, kind: ExerciseKind) {}

    /** The session was finished; stop the exercise before the open HR bucket is flushed. */
    suspend fun onFinished(sessionId: String) {}

    /** A set was written (queued for upload) by a write the account gate accepted. */
    fun onQueued(sessionId: String) {}

    /** After [onFinished]: the Finish-time heart-rate upload returned (or failed, or timed out). */
    fun afterHeartRateRecorded(sessionId: String) {}

    /** The account changed under the session (see [AccountGate]). */
    fun onEnded() {}

    companion object {
        val NONE = object : SessionHooks {}
    }
}

/** Without a rest in the plan the watch rests 90 s (spec §7.10) and says so. */
const val DEFAULT_REST_S = 90

/** wger `repetitions_unit` 4 = minutes. */
const val MINUTES_UNIT = 4

/** Strength (and timed without a plan): no interaction for this long raises the idle prompt (fix I5). */
val IDLE_AFTER: Duration = Duration.ofMinutes(30)

/** Timed days: the idle prompt comes this long after the planned duration. */
val TIMED_GRACE: Duration = Duration.ofMinutes(15)

/** No answer to the idle prompt for this long ends the session. */
val IDLE_ANSWER: Duration = Duration.ofMinutes(5)

/** The second buzz comes this long after the prompt (one minute before the end). */
val IDLE_FINAL_WARNING: Duration = Duration.ofMinutes(4)

const val NOTE_IDLE = "Ended after no activity"

const val NOTE_WATCH_ENDED = "The watch stopped heart rate tracking; the session was saved"

/** The face [this] workout shows: an edit, a running rest, the All-done page, the current exercise's set face or its finished face. */
fun Workout.toState(): SessionState.Strength = when {
    edit != null -> SessionState.EditSet(this)
    rest != null -> SessionState.Rest(this)
    onAllDone -> SessionState.AllDone(this)
    pages.getOrNull(current)?.open == true -> SessionState.Set(this)
    else -> SessionState.ExerciseDone(this)
}

/** The running rest of a strength state (the rest face or an edit over it); null otherwise. */
fun SessionState.restTimer(): RestTimer? = (this as? SessionState.Strength)?.workout?.rest

/** States after which nothing more happens in the session. */
fun SessionState.isTerminal(): Boolean =
    this is SessionState.Finished || this == SessionState.Ended || this == SessionState.DoneToday

/**
 * One gym-mode session on the watch: the set / rest loop driven by the session's logs (so a set logged
 * on the phone advances the watch too), timed cardio and mobility days, the idle end, and the finish
 * (session end, HR flush and record).
 *
 * Plain Kotlin with no Android types, so it is tested on the JVM against a real PowerSync database.
 * Every local write goes through [gate] with the account epoch taken at construction; once the
 * account changes the state becomes [SessionState.Ended] and nothing more is written.
 */
class SessionViewModel(
    private val store: GymStore,
    private val hr: SessionHr?,
    private val clock: Clock,
    private val gate: AccountGate,
    private val scope: CoroutineScope,
    private val elapsed: ElapsedClock,
    private val hooks: SessionHooks = SessionHooks.NONE,
) {
    private val epoch = gate.epoch.value
    private val actions = Mutex()

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<SessionEvent> = _events.asSharedFlow()

    @Volatile var sessionId: String? = null
        private set

    @Volatile var day: DayPlan? = null
        private set

    private var kind: ExerciseKind = ExerciseKind.STRENGTH
    private var timedEntry: SlotEntryPlan? = null
    private var logsJob: Job? = null
    private var restJob: Job? = null
    private var idleJob: Job? = null

    // Idle end (fix I5): the last interaction on the elapsed clock and as an instant (the end time an
    // idle end writes), and when the prompt appeared.
    @Volatile private var lastActivityMs = elapsed.elapsedMs()
    @Volatile private var lastActivityAt: Instant = clock.instant()
    @Volatile private var promptAtMs = 0L
    @Volatile private var idleEndAt: Instant? = null
    @Volatile private var idleEndMs = 0L
    @Volatile private var warnedFinal = false

    // Timed days (fix R1/R2): the start as an instant and the last "Continue" on the idle prompt.
    @Volatile private var timedStartAt: Instant = clock.instant()
    @Volatile private var lastContinueMs = Long.MIN_VALUE
    @Volatile private var lastContinueAt: Instant = clock.instant()

    /** The live bpm for the screens (null without HR). */
    val bpm: StateFlow<Int?>? get() = hr?.bpm

    /** The live reading with its sample time, for the screens (null without HR). */
    val reading: StateFlow<HrReading?>? get() = hr?.reading

    private val epochJob: Job = scope.launch {
        gate.epoch.first { it != epoch }
        restJob?.cancel()
        logsJob?.cancel()
        idleJob?.cancel()
        // A session that already finished stays as it is; its writes are done.
        val before = _state.getAndUpdate { if (it.isTerminal()) it else SessionState.Ended }
        if (!before.isTerminal()) hooks.onEnded()
    }

    private fun move(s: SessionState) {
        _state.update { if (gate.epoch.value != epoch) SessionState.Ended else s }
        if (_state.value.isTerminal()) release()
    }

    /** Stops the background waits (epoch watcher, idle ticker, timers) once the session is over (M7). */
    private fun release() {
        idleJob?.cancel()
        restJob?.cancel()
        logsJob?.cancel()
        if (_state.value != SessionState.Ended) epochJob.cancel()
    }

    /** The screen was closed for good: release everything this view model waits on (M7). */
    fun close() {
        idleJob?.cancel()
        restJob?.cancel()
        logsJob?.cancel()
        epochJob.cancel()
    }

    private fun ended(): Boolean = gate.epoch.value != epoch || _state.value == SessionState.Ended

    private fun touch() {
        lastActivityMs = elapsed.elapsedMs()
        lastActivityAt = clock.instant()
    }

    /** Opens today's [day]: the session starts at once (nothing is asked first). */
    suspend fun begin(day: DayPlan, kind: ExerciseKind) = actions.withLock {
        if (_state.value != SessionState.Idle || ended()) return@withLock
        this.day = day
        this.kind = kind
        touch()
        startLocked()
    }

    private suspend fun startLocked() {
        val d = day ?: return
        val now = clock.instant()
        val minutes = d.entries.firstOrNull { it.target.repsUnit == MINUTES_UNIT }
        val timed = kind != ExerciseKind.STRENGTH && minutes != null
        suspend fun complete(sid: String) =
            if (timed) store.hasLog(sid, minutes!!.slotEntryId) else currentStep(d, store.sessionLogs(sid).first()) == null
        // Fix I4 + ruling T13-session: a finished day reopens read-only. An ended session is never joined
        // for new logging (Flutter's log-time rule); when one of today's ended sessions completed the plan,
        // nothing is started or written. Decided before any hook or write.
        if (store.finishedToday(d.routineId, now).any { complete(it) }) {
            move(SessionState.DoneToday)
            return
        }
        val id = gate.ifCurrent(epoch) { store.startOrJoin(d, now) } ?: return
        val (start, end) = store.sessionTimes(id)
        val logs = if (timed) null else store.sessionLogs(id).first()
        sessionId = id
        hr?.attach(id)
        if (ended()) return
        hooks.onStarted(id, kind)
        if (timed) {
            timedEntry = minutes
            val nowMs = elapsed.elapsedMs()
            // M4: an open session joined after a restart keeps its start (datetime_start).
            val joined = end == null && start != null && !start.isAfter(now)
            val ranMs = if (joined) Duration.between(start, now).toMillis() else 0L
            timedStartAt = if (joined) start!! else now
            move(SessionState.Timed(kind, minutes!!.target.reps?.toInt(), minutes.comment, nowMs - ranMs))
            // R1: a session joined long after its planned end (process death) is idle at once.
            checkIdleLocked()
        } else {
            move(startWorkout(d, logs!!).toState())
            logsJob = scope.launch { store.sessionLogs(id).collect { onLogs(it) } }
        }
        idleJob = scope.launch {
            while (true) {
                delay(IDLE_TICK_MS)
                checkIdle()
            }
        }
    }

    /**
     * Applies [rule] to the workout in one atomic update: a strength state becomes the rule's result;
     * once the account changed it becomes [SessionState.Ended]; any other state is left as it is.
     */
    private fun change(rule: (Workout) -> Workout) {
        _state.update { s ->
            when {
                s !is SessionState.Strength -> s
                gate.epoch.value != epoch -> SessionState.Ended
                else -> rule(s.workout).toState()
            }
        }
        if (_state.value.isTerminal()) release()
    }

    /** The session's logs changed (the watch or the phone logged): counts, resets and §5.3 cases 2 to 4. */
    private suspend fun onLogs(logs: List<LogRow>) = actions.withLock {
        val d = day ?: return@withLock
        // The idle prompt is reconciled by Continue.
        change { it.withLogs(d, logs) }
    }

    /** The pager settled on page [index] (the All-done page is pages.size); counts as activity. */
    fun selectPage(index: Int) {
        touch()
        change { it.select(index) }
    }

    /**
     * [steps] crown detents or +/- taps on [field] of page [index]'s set. A page other than the current exercise (a
     * tap that reached a page the workout has moved away from) only becomes current; the wearer's next tap adjusts.
     */
    fun adjust(index: Int, field: Field, steps: Int) {
        touch()
        change { if (it.current != index) it.select(index) else it.adjusted(field, steps) }
    }

    /** "Add set" (§5.4) on page [index]: one more set of that exercise for this session; nothing is written. As [adjust], a page other than the current one only becomes current. */
    fun addSet(index: Int) {
        touch()
        change { if (it.current != index) it.select(index) else it.addSet() }
    }

    /**
     * Opens logged set [logId] of page [page] for editing; counts as activity. As [adjust], a page other than the
     * current one only becomes current.
     */
    fun openEdit(page: Int, logId: String) {
        touch()
        change { if (it.current != page) it.select(page) else it.openEdit(page, logId) }
    }

    /** An edit adjuster; ignored while the Save runs. Counts as activity. */
    fun adjustEdit(field: Field, steps: Int) {
        touch()
        change { it.editAdjusted(field, steps) }
    }

    /** Leaves the edit without saving; ignored while the Save runs. Counts as activity. */
    fun cancelEdit() {
        touch()
        change { w -> w.edit?.takeUnless { it.saving }?.let { w.editClosed(it.logId) } ?: w }
    }

    /**
     * Saves the edit: one UPDATE of the row's changed fields through the account gate, then the edit
     * closes. Nothing is written when nothing changed, the row is gone or the account changed. Counts as activity.
     */
    suspend fun saveEdit() = actions.withLock {
        touch()
        val before = (_state.value as? SessionState.EditSet)?.edit ?: return@withLock
        // Marked and captured in one atomic update (the lambda may run more than once: it writes no local).
        val after = _state.updateAndGet { s ->
            if (s is SessionState.EditSet && !s.edit.saving && s.edit.logId == before.logId && gate.epoch.value == epoch) {
                s.workout.editSaving().toState()
            } else {
                s
            }
        }
        val draft = (after as? SessionState.EditSet)?.edit?.takeIf { it.saving && it.logId == before.logId } ?: return@withLock
        try {
            saveLocked(draft)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warning("saveEdit failed: ${e.javaClass.simpleName}")
            change { it.editClosed(draft.logId) }
        } finally {
            // Cancelled (or left saving any other way): never stay stuck on a saving draft.
            change { w -> if (w.edit?.logId == draft.logId && w.edit.saving) w.editClosed(draft.logId) else w }
        }
    }

    private suspend fun saveLocked(draft: SetEdit) {
        val delta = draft.logChange()
        val id = sessionId
        val d = day
        if (delta == null || id == null || d == null) {
            change { it.editClosed(draft.logId) }
            return
        }
        val result = gate.ifCurrent(epoch) {
            store.updateLog(id, draft.logId, draft.original.weightUnit, draft.original.repsUnit, delta)
        }
        if (result != LogUpdate.WRITTEN) {
            change { it.editClosed(draft.logId) }
            return
        }
        hooks.onQueued(id)
        val logs = store.sessionLogs(id).first()
        change { it.afterSave(d, logs, draft.logId) }
    }

    /** The app was opened again while the session runs: the All-done page when it exists. Not activity. */
    fun reopened() {
        change(Workout::reopened)
    }

    /**
     * Logs page [index]'s set as entered: nothing checks it. A page other than the current exercise only becomes
     * current (as [adjust]), so a tap never writes a row for an exercise other than the one it was shown.
     */
    suspend fun logSet(index: Int) = actions.withLock {
        val current = _state.value
        if (current is SessionState.Strength && current.workout.current != index) {
            touch()
            change { if (it.current != index) it.select(index) else it }
            return@withLock
        }
        val s = current as? SessionState.Set ?: return@withLock
        if (ended()) return@withLock
        touch()
        writeLocked(s)
    }

    private suspend fun writeLocked(s: SessionState.Set) {
        val d = day ?: return
        val id = sessionId ?: return
        val t = s.step.entry.target
        gate.ifCurrent(epoch) {
            store.logSet(id, d, s.step.entry, s.reps, t.repsUnit, s.weight, t.weightUnit, s.rir, clock.instant())
        } ?: return
        hooks.onQueued(id)
        val planned = t.restS?.takeIf { it > 0 }
        val seconds = planned ?: DEFAULT_REST_S
        val timer = RestTimer(elapsed.elapsedMs() + seconds * 1000L, seconds, defaulted = planned == null)
        val logs = store.sessionLogs(id).first()
        change { it.resting(timer).withLogs(d, logs) }
        restJob = scope.launch {
            delay(seconds * 1000L)
            restOver(vibrate = true)
        }
    }

    /** Ends the rest early. */
    suspend fun skipRest() {
        touch()
        restJob?.cancel()
        restOver(vibrate = false)
    }

    /** The rest ended (timer, alarm) or was skipped; only from [SessionState.Rest]. */
    private suspend fun restOver(vibrate: Boolean) = actions.withLock {
        if (_state.value.restTimer() == null || ended()) return@withLock
        val d = day ?: return@withLock
        val id = sessionId ?: return@withLock
        if (vibrate) _events.tryEmit(SessionEvent.RestOver)
        val logs = store.sessionLogs(id).first()
        change { it.withLogs(d, logs).restEnded() }
    }

    /**
     * The idle rule (fix I5, R1, R2), checked every 30 s and by the app's wake-up alarm, on the elapsed
     * clock: strength (and timed without a planned duration) after 30 min without interaction; timed 15
     * min after max(start + planned, last Continue). The prompt vibrates, and again after 4 min; no
     * answer within 5 min ends the session. Any exit from the prompt ends at the idle end: the last
     * activity (strength) or max(start + planned, last Continue) (timed), minutes counted up to there.
     */
    suspend fun checkIdle() {
        val finished = actions.withLock { checkIdleLocked() }
        // Not inline: the idle ticker that may be running this is cancelled by the finish.
        finished?.let { id -> scope.launch { afterFinish(id) } }
    }

    /**
     * A timed day's idle anchor (fix R1/R2): max(start + planned, last Continue) on the elapsed clock
     * and as an instant; null without a planned duration.
     */
    private fun timedAnchor(s: SessionState.Timed): Pair<Long, Instant>? {
        val planned = s.plannedMinutes ?: return null
        val plannedMs = Duration.ofMinutes(planned.toLong()).toMillis()
        val endMs = s.startedAtElapsedMs + plannedMs
        val endAt = timedStartAt.plusMillis(plannedMs)
        return if (lastContinueMs > endMs) lastContinueMs to lastContinueAt else endMs to endAt
    }

    private suspend fun checkIdleLocked(): String? {
        if (ended()) return null
        val now = elapsed.elapsedMs()
        when (val s = _state.value) {
            is SessionState.IdlePrompt -> {
                // W-2: ended without the user's confirmation: tagged, never closes a run/strength day.
                if (now - promptAtMs >= IDLE_ANSWER.toMillis()) return finishLocked(note = NOTE_IDLE, endMarker = ENDED_IDLE)
                if (!warnedFinal && now - promptAtMs >= IDLE_FINAL_WARNING.toMillis()) {
                    warnedFinal = true
                    _events.tryEmit(SessionEvent.IdleFinalWarning)
                }
            }
            is SessionState.Timed -> {
                val anchor = timedAnchor(s)
                if (anchor != null) {
                    if (now >= anchor.first + TIMED_GRACE.toMillis()) prompt(s, endAt = anchor.second, endMs = anchor.first)
                } else if (now - lastActivityMs >= IDLE_AFTER.toMillis()) {
                    prompt(s, endAt = lastActivityAt, endMs = lastActivityMs)
                }
            }
            is SessionState.Strength ->
                if (now - lastActivityMs >= IDLE_AFTER.toMillis()) prompt(s, endAt = lastActivityAt, endMs = lastActivityMs)
            else -> Unit
        }
        return null
    }

    private fun prompt(resume: SessionState, endAt: Instant, endMs: Long) {
        promptAtMs = elapsed.elapsedMs()
        idleEndAt = endAt
        idleEndMs = endMs
        warnedFinal = false
        move(SessionState.IdlePrompt(resume))
        _events.tryEmit(SessionEvent.IdlePrompt)
    }

    /**
     * When the next timed decision is due on the elapsed clock (rest end, idle prompt, second buzz,
     * idle end), for the app's wake-up alarm (fix R3); null when nothing is pending.
     */
    fun nextDeadlineMs(): Long? {
        if (ended()) return null
        val idle = lastActivityMs + IDLE_AFTER.toMillis()
        return when (val s = _state.value) {
            is SessionState.IdlePrompt ->
                promptAtMs + (if (warnedFinal) IDLE_ANSWER else IDLE_FINAL_WARNING).toMillis()
            is SessionState.Timed -> timedAnchor(s)?.let { it.first + TIMED_GRACE.toMillis() } ?: idle
            is SessionState.Strength -> s.restTimer()?.let { minOf(it.endsAtElapsedMs, idle) } ?: idle
            else -> null
        }
    }

    /** The wake-up alarm fired (fix R3): a due rest end, then the idle rule. */
    suspend fun tick() {
        val rest = _state.value.restTimer()
        if (rest != null && rest.endsAtElapsedMs <= elapsed.elapsedMs()) {
            restJob?.cancel()
            restOver(vibrate = true)
        }
        checkIdle()
    }

    /** "Continue" on the idle prompt. */
    suspend fun continueSession() = actions.withLock {
        val p = _state.value as? SessionState.IdlePrompt ?: return@withLock
        if (ended()) return@withLock
        touch()
        lastContinueMs = elapsed.elapsedMs()
        lastContinueAt = clock.instant()
        val r = p.resume
        if (r !is SessionState.Strength) {
            move(r)
            return@withLock
        }
        // What happened during the prompt is handled now: log changes against the page, a rest that ran out.
        val d = day ?: return@withLock
        val id = sessionId ?: return@withLock
        var w = r.workout.withLogs(d, store.sessionLogs(id).first())
        val rest = w.rest
        if (rest != null && rest.endsAtElapsedMs <= elapsed.elapsedMs()) {
            restJob?.cancel()
            w = w.restEnded()
        }
        move(w.toState())
    }

    /** Health Services ended the exercise (superseded, permission lost): save the session as it is (fix I2). */
    suspend fun endedByWatch() {
        val id = actions.withLock {
            if (ended() || _state.value.isTerminal()) return@withLock null
            finishLocked(note = NOTE_WATCH_ENDED)
        } ?: return
        afterFinish(id)
    }

    /**
     * Finishes the session: a timed day logs one log in whole minutes (`repetitions_unit` 4; under a
     * minute nothing is logged), the session gets its end time, then the exercise stops and the HR
     * queue is flushed and recorded.
     */
    suspend fun finish() {
        val id = actions.withLock {
            touch()
            finishLocked()
        } ?: return
        afterFinish(id)
    }

    /** [endMarker]: appended to the session's notes in the same write as its end ([ENDED_IDLE]). */
    private suspend fun finishLocked(end: Instant? = null, timedUpToMs: Long? = null, note: String? = null, endMarker: String? = null): String? {
        val s = _state.value
        if (ended() || s.isTerminal() || s == SessionState.Idle) return null
        val id = sessionId ?: return null
        val d = day ?: return null
        // R1: every exit from the idle prompt (Finish, the watch, the timeout) ends at the
        // idle end: the last activity (strength) or max(start + planned, last Continue) (timed).
        val fromPrompt = s is SessionState.IdlePrompt
        val at = end ?: (if (fromPrompt) idleEndAt else null) ?: clock.instant()
        val upTo = timedUpToMs ?: (if (fromPrompt) idleEndMs else null)
        val timed = (s as? SessionState.Timed) ?: ((s as? SessionState.IdlePrompt)?.resume as? SessionState.Timed)
        val entry = timedEntry
        if (timed != null && entry != null) {
            val minutes = ((upTo ?: elapsed.elapsedMs()) - timed.startedAtElapsedMs) / 60_000L
            if (minutes >= 1) {
                gate.ifCurrent(epoch) {
                    store.logSet(id, d, entry, minutes.toDouble(), MINUTES_UNIT, null, null, null, at)
                } ?: return null
                hooks.onQueued(id)
            }
        }
        gate.ifCurrent(epoch) { store.finish(id, at, endMarker) } ?: return null
        move(SessionState.Finished(note))
        return id
    }

    /** The hold after Finish starts in [SessionHooks.onFinished]; it is told once the heart-rate upload returned, whatever happened. */
    private suspend fun afterFinish(id: String) {
        hooks.onFinished(id)
        try {
            hr?.finish()
        } finally {
            hooks.afterHeartRateRecorded(id)
        }
    }

    companion object {
        const val IDLE_TICK_MS = 30_000L
        private val log: Logger = Logger.getLogger(SessionViewModel::class.java.name)
    }
}
