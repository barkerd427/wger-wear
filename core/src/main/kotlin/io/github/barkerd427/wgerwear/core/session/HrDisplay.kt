package io.github.barkerd427.wgerwear.core.session

import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/** A reading is old when its sample time is more than this before now (three 5 s buckets). */
val HR_STALE_AFTER: Duration = Duration.ofSeconds(15)

/** The latest valid heart-rate sample with its own time. */
data class HrReading(val bpm: Int, val at: Instant)

/** What Health Services says about the heart-rate sensor. */
enum class HrAvailability { UNKNOWN, ACQUIRING, AVAILABLE, OFF_BODY, UNAVAILABLE }

/** What the heart-rate line shows. */
sealed interface HrDisplay {
    data object Off : HrDisplay
    data object Waiting : HrDisplay
    data class Fresh(val bpm: Int) : HrDisplay
    data class Stale(val bpm: Int) : HrDisplay
    data object OffWrist : HrDisplay
    data object NoSignal : HrDisplay
}

/** Heart off, then the sensor's state, then the age of the last reading. UNKNOWN and ACQUIRING show the reading. */
fun hrDisplay(hrOn: Boolean, reading: HrReading?, availability: HrAvailability, now: Instant): HrDisplay = when {
    !hrOn -> HrDisplay.Off
    availability == HrAvailability.OFF_BODY -> HrDisplay.OffWrist
    availability == HrAvailability.UNAVAILABLE -> HrDisplay.NoSignal
    reading == null -> HrDisplay.Waiting
    Duration.between(minOf(reading.at, now), now) > HR_STALE_AFTER -> HrDisplay.Stale(reading.bpm)
    else -> HrDisplay.Fresh(reading.bpm)
}

/** [hrDisplay] over the flows and a ticker, so a reading turns old without a new sample. */
fun hrDisplays(
    hrOn: Flow<Boolean>,
    reading: Flow<HrReading?>,
    availability: Flow<HrAvailability>,
    clock: Clock,
    tickMs: Long = 1_000,
): Flow<HrDisplay> {
    val ticks = flow {
        while (true) {
            emit(Unit)
            delay(tickMs)
        }
    }
    return combine(hrOn, reading, availability, ticks) { on, r, a, _ -> hrDisplay(on, r, a, clock.instant()) }
        .distinctUntilChanged()
}
