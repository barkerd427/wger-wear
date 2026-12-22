package io.github.barkerd427.wgerwear.core.sync

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan

/** The next set to do: set [setIndex] (1-based) of [ofSets] of [entry]. */
data class Step(val entry: SlotEntryPlan, val setIndex: Int, val ofSets: Int)

/**
 * The current set, derived only from the session's logs, so watch and phone agree whoever logged.
 * A log counts for the entry with its `slot_entry_id`; a log without one counts by `exercise_id`
 * when that exercise appears in exactly one entry of the day (else it counts for nothing). The first
 * entry, in plan order, with fewer logs than `sets` wins; null when every entry is done.
 */
fun currentStep(day: DayPlan, logs: List<LogRow>): Step? {
    val counts = HashMap<Long, Int>()
    for (slot in matchedSlots(day, logs)) {
        if (slot != null) counts[slot] = (counts[slot] ?: 0) + 1
    }
    return day.entries.firstNotNullOfOrNull { e ->
        val done = counts[e.slotEntryId] ?: 0
        if (done < e.sets) Step(e, done + 1, e.sets) else null
    }
}

/** For each log, in order, the slotEntryId of the day's entry it counts for, or null (§5.1). */
fun matchedSlots(day: DayPlan, logs: List<LogRow>): List<Long?> {
    val byExercise = day.entries.groupBy { it.exerciseId }
    val slots = day.entries.mapTo(HashSet()) { it.slotEntryId }
    return logs.map { log ->
        if (log.slotEntryId != null) log.slotEntryId.takeIf { it in slots }
        else byExercise[log.exerciseId]?.singleOrNull()?.slotEntryId
    }
}
