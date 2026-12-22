package io.github.barkerd427.wgerwear.session

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.clearUpdateCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.ExerciseUpdate
import androidx.health.services.client.endExercise
import androidx.health.services.client.getCapabilities
import androidx.health.services.client.getCurrentExerciseInfo
import androidx.health.services.client.startExercise
import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Live heart rate during a session. */
interface HrSource {
    /**
     * The readings; one collector. After [stop] it delivers what the exercise still sent (its final
     * batch) and then completes, so the collector can drain it (Task 10 fix I1).
     */
    val samples: Flow<HrSample>

    /** Emits once when Health Services ends the exercise on its own (superseded, permission lost, ...). */
    val systemEnded: Flow<Unit>

    /** What the heart-rate sensor reports; UNKNOWN until Health Services says. */
    val availability: StateFlow<HrAvailability>
    suspend fun start(kind: ExerciseKind)

    /** Ends the exercise, waits (bounded) for its final update, then completes [samples]. */
    suspend fun stop()
}

/** The user's answer when another app is recording an exercise (fix I3). */
enum class HrChoice { TAKE_OVER, WITHOUT_HR }

enum class HrPlan { START, ASK, NONE }

/**
 * Whether a session starts the Health Services exercise (fix I3): never without the heart-rate
 * permission; another app's running exercise is never taken over without asking.
 */
fun hrPlan(otherAppActive: Boolean, permitted: Boolean, choice: HrChoice?): HrPlan = when {
    !permitted -> HrPlan.NONE
    choice == HrChoice.WITHOUT_HR -> HrPlan.NONE
    !otherAppActive -> HrPlan.START
    choice == HrChoice.TAKE_OVER -> HrPlan.START
    else -> HrPlan.ASK
}

/**
 * `ExerciseTrackedStatus` values (health-services-client 1.1.0: OTHER_APP_IN_PROGRESS = 1,
 * OWNED_EXERCISE_IN_PROGRESS = 2). Lint reports the Kotlin companion constants as RestrictedApi, so they
 * are mirrored here; HrPlanTest checks them against the library.
 */
const val TRACKED_OTHER_APP = 1
const val TRACKED_OWNED = 2

/**
 * `DataTypeAvailability` ids (health-services-client 1.1.0). Mirrored like the tracked-status values
 * above (lint flags the library's companion constants); HrPlanTest checks them against the library.
 */
const val AVAILABILITY_UNKNOWN = 0
const val AVAILABILITY_AVAILABLE = 1
const val AVAILABILITY_ACQUIRING = 2
const val AVAILABILITY_UNAVAILABLE = 3
const val AVAILABILITY_OFF_BODY = 4

/** The sensor state for a `DataTypeAvailability` id; an id this app does not know is UNKNOWN. */
fun hrAvailabilityOf(id: Int): HrAvailability = when (id) {
    AVAILABILITY_AVAILABLE -> HrAvailability.AVAILABLE
    AVAILABILITY_ACQUIRING -> HrAvailability.ACQUIRING
    AVAILABILITY_UNAVAILABLE -> HrAvailability.UNAVAILABLE
    AVAILABILITY_OFF_BODY -> HrAvailability.OFF_BODY
    else -> HrAvailability.UNKNOWN
}

/** The sensor state a callback reports, or null when it is not about heart rate (ignored). */
fun hrAvailabilityFor(dataType: DataType<*, *>, availability: Availability): HrAvailability? =
    if (dataType == DataType.HEART_RATE_BPM && availability is DataTypeAvailability) hrAvailabilityOf(availability.id) else null

/**
 * Fix R4: "Continue without heart rate" was chosen because another app was recording. If that is no
 * longer so when the session opens, the choice is dropped and heart rate starts as usual.
 */
fun reconsiderChoice(choice: HrChoice?, otherAppActiveNow: Boolean): HrChoice? =
    if (choice == HrChoice.WITHOUT_HR && !otherAppActiveNow) null else choice

/** Fix I2: our own exercise left running (crash, kill) with no live session is ended. */
fun shouldEndLeftover(trackedStatus: Int, liveSession: Boolean): Boolean =
    trackedStatus == TRACKED_OWNED && !liveSession

fun hrPermission(sdk: Int): String = if (sdk >= 36) "android.permission.health.READ_HEART_RATE" else "android.permission.BODY_SENSORS"

fun hrPermitted(sdk: Int, granted: (String) -> Boolean): Boolean = granted(hrPermission(sdk))

/**
 * A `health` foreground service needs one of its prerequisite permissions (M5): heart rate (BODY_SENSORS
 * up to API 35, health.READ_HEART_RATE on 36) or ACTIVITY_RECOGNITION. Without one the service is not
 * started at all.
 */
fun fgsPermitted(sdk: Int, granted: (String) -> Boolean): Boolean =
    hrPermitted(sdk, granted) || granted("android.permission.ACTIVITY_RECOGNITION")

/** The current Health Services exercise, as far as this app is concerned. */
interface ExerciseProbe {
    /** `ExerciseTrackedStatus` of the current exercise. */
    suspend fun trackedStatus(): Int
    suspend fun end()
}

class HealthServicesProbe(context: Context) : ExerciseProbe {
    private val client = HealthServices.getClient(context).exerciseClient
    override suspend fun trackedStatus(): Int = client.getCurrentExerciseInfo().exerciseTrackedStatus
    override suspend fun end() {
        client.endExercise()
    }
}

/** Fix I2: ends our own leftover exercise when no session is live. Never throws. */
suspend fun endLeftoverExercise(probe: ExerciseProbe, liveSession: Boolean) {
    try {
        if (shouldEndLeftover(probe.trackedStatus(), liveSession)) {
            probe.end()
            Log.i("wger-wear", "ended a leftover exercise of this app")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("wger-wear", "exercise check failed: ${e.javaClass.simpleName}")
    }
}

/**
 * The Health Services exercise type for a session kind: STRENGTH -> WEIGHTLIFTING, WALK -> WALKING,
 * RUN -> RUNNING, TREADMILL -> RUNNING_TREADMILL, ELLIPTICAL -> ELLIPTICAL, OTHER_CARDIO -> WORKOUT,
 * MOBILITY -> YOGA; a type the device does not list in `getCapabilities()` falls back to WORKOUT.
 */
fun exerciseTypeFor(kind: ExerciseKind, supported: Set<ExerciseType>): ExerciseType {
    val wanted = when (kind) {
        ExerciseKind.STRENGTH -> ExerciseType.WEIGHTLIFTING
        ExerciseKind.WALK -> ExerciseType.WALKING
        ExerciseKind.RUN -> ExerciseType.RUNNING
        ExerciseKind.TREADMILL -> ExerciseType.RUNNING_TREADMILL
        ExerciseKind.ELLIPTICAL -> ExerciseType.ELLIPTICAL
        ExerciseKind.OTHER_CARDIO -> ExerciseType.WORKOUT
        ExerciseKind.MOBILITY -> ExerciseType.YOGA
    }
    return if (wanted in supported) wanted else ExerciseType.WORKOUT
}

/**
 * [HrSource] over a Health Services exercise (`androidx.health:health-services-client` 1.1.0,
 * `ExerciseClient`): one exercise of the kind's type with `HEART_RATE_BPM` (when that type supports
 * it), no GPS, no auto-pause. Sample times come from `SampleDataPoint.getTimeInstant(boot)`, the
 * documented conversion from the point's time since boot.
 *
 * `startExercise` would end another app's exercise (Health Services allows one at a time), so the
 * controller only calls [start] after asking ([hrPlan], fix I3).
 */
class HealthServicesHrSource(context: Context) : HrSource {
    private val client = HealthServices.getClient(context).exerciseClient

    // A channel, not a SharedFlow: what is buffered when the exercise ends is still delivered, and
    // closing it after the final update lets the collector drain and finish (fix I1).
    private val _samples = Channel<HrSample>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val samples: Flow<HrSample> = _samples.receiveAsFlow()

    private val _availability = MutableStateFlow(HrAvailability.UNKNOWN)
    override val availability: StateFlow<HrAvailability> = _availability.asStateFlow()

    /** Completed by the update whose state is ended (our endExercise, or the system's). */
    private val endedUpdate = CompletableDeferred<Unit>()

    private val _ended = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    override val systemEnded: Flow<Unit> = _ended.asSharedFlow()

    /** Set before our own endExercise, so only an end we did not ask for is reported. */
    @Volatile private var stopping = false

    private val callback = object : ExerciseUpdateCallback {
        override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
            val boot = Instant.ofEpochMilli(System.currentTimeMillis() - SystemClock.elapsedRealtime())
            for (p in update.latestMetrics.getData(DataType.HEART_RATE_BPM)) {
                _samples.trySend(HrSample(p.getTimeInstant(boot), p.value.roundToInt()))
            }
            if (update.exerciseStateInfo.state.isEnded) {
                endedUpdate.complete(Unit)
                if (!stopping) {
                    Log.w(TAG, "exercise ended by the system (end reason ${update.exerciseStateInfo.endReason})")
                    _ended.tryEmit(Unit)
                }
            }
        }

        override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) = Unit

        override fun onRegistered() = Unit

        override fun onRegistrationFailed(throwable: Throwable) {
            Log.w(TAG, "exercise callback registration failed: ${throwable.javaClass.simpleName}")
        }

        override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {
            hrAvailabilityFor(dataType, availability)?.let { _availability.value = it }
        }
    }

    override suspend fun start(kind: ExerciseKind) {
        val caps = client.getCapabilities()
        val type = exerciseTypeFor(kind, caps.supportedExerciseTypes)
        val hr = runCatching { DataType.HEART_RATE_BPM in caps.getExerciseTypeCapabilities(type).supportedDataTypes }.getOrDefault(false)
        stopping = false
        client.setUpdateCallback(callback)
        client.startExercise(
            ExerciseConfig.Builder(type)
                .setDataTypes(if (hr) setOf(DataType.HEART_RATE_BPM) else emptySet())
                .setIsAutoPauseAndResumeEnabled(false)
                .setIsGpsEnabled(false)
                .build(),
        )
        Log.i(TAG, "exercise started: $type (heart rate ${if (hr) "on" else "not supported"})")
    }

    override suspend fun stop() {
        stopping = true
        try {
            // W-6: every Health Services call here is bounded: a binder future that never completes must
            // not hold Stop / Finish (the controllers bound the whole stop as well).
            val ended = runCatching { withTimeoutOrNull(CALL_LIMIT_MS) { client.endExercise() } != null }
                .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "endExercise failed: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            // Fix I1: the ended update carries the last batch (data is batched with the screen off); wait
            // for it before the callback goes, bounded so a missing update never blocks Stop / Finish.
            if (ended && withTimeoutOrNull(FINAL_UPDATE_WAIT_MS) { endedUpdate.await() } == null) {
                Log.w(TAG, "no ended update within ${FINAL_UPDATE_WAIT_MS} ms")
            }
            runCatching { withTimeoutOrNull(CALL_LIMIT_MS) { client.clearUpdateCallback(callback) } }
                .onFailure { if (it is CancellationException) throw it }
        } finally {
            _samples.close()
        }
    }

    private companion object {
        const val TAG = "wger-wear"
        const val FINAL_UPDATE_WAIT_MS = 3_000L
        const val CALL_LIMIT_MS = 2_000L
    }
}
