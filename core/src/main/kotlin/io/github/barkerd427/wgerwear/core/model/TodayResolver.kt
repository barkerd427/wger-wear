package io.github.barkerd427.wgerwear.core.model

import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** Non-template routine with `start <= today <= end`; newest `start`, then newest `created`, wins. */
fun currentRoutine(rows: List<RoutineRow>, today: LocalDate): RoutineRow? =
    rows.filter { !it.isTemplate && !today.isBefore(it.start) && !today.isAfter(it.end) }
        .maxWithOrNull(compareBy<RoutineRow> { it.start }.thenBy { it.created })

sealed interface Today {
    data class Workout(val day: DayPlan, val stale: Boolean) : Today
    data class Rest(val stale: Boolean) : Today
    /** [partlyUnreadable]: some rows were skipped as malformed, so this may not be a true "no plan". */
    data class NoPlan(val partlyUnreadable: Boolean = false) : Today
}

/** How old the cached plan may be before it counts as stale (and how often an app-open refresh may run). */
val STALE_AFTER: Duration = Duration.ofHours(1)

/** The plan shown is old enough that opening the app should refresh it; a missing plan is never stale. */
fun Today.planStale(): Boolean = when (this) {
    is Today.Workout -> stale
    is Today.Rest -> stale
    is Today.NoPlan -> false
}

/**
 * Matches by calendar date (never elapsed hours, so the 25 hour DST day is safe).
 * [skipped] is the number of malformed rows dropped while parsing the routines list and the cached plan
 * (sum of `Parsed.skipped`); when nothing is found for today it surfaces as `NoPlan.partlyUnreadable`.
 */
fun resolveToday(
    rows: List<RoutineRow>,
    cached: Map<Long, List<DayPlan>>,
    today: LocalDate,
    cacheFetchedAt: Instant?,
    now: Instant,
    skipped: Int = 0,
): Today {
    val noPlan = Today.NoPlan(partlyUnreadable = skipped > 0)
    val routine = currentRoutine(rows, today) ?: return noPlan
    val day = cached[routine.id]?.firstOrNull { it.date == today } ?: return noPlan
    val stale = cacheFetchedAt == null || Duration.between(cacheFetchedAt, now) > STALE_AFTER
    return if (day.isRest) Today.Rest(stale) else Today.Workout(day, stale)
}
