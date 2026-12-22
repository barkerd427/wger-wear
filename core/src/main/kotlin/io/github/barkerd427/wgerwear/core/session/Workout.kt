package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.model.weightStep
import io.github.barkerd427.wgerwear.core.sync.LogRow
import io.github.barkerd427.wgerwear.core.sync.matchedSlots

/** One exercise of the day. [sets]: its set count for this session (planned, raised by Add set). [reps], [weight], [rir]: what Log writes next. */
data class ExercisePage(val entry: SlotEntryPlan, val logged: Int, val sets: Int, val reps: Double?, val weight: Double?, val rir: Double?) {
    val open: Boolean get() = logged < sets

    /** The next set's number (1-based); meaningful while [open]. */
    val setIndex: Int get() = logged + 1
}

data class RestTimer(val endsAtElapsedMs: Long, val seconds: Int, val defaulted: Boolean)

/**
 * The strength session as the screens show it. [current]: index of the current exercise (0 on a day
 * without entries). [onAllDone]: the wearer is on the All-done page. [rest]: the session's rest timer.
 * [doneLogs]: each page's matched logs by slot entry id, oldest first. [adjustedPages]: slot entry ids adjusted since their last carry.
 * [edit]: a logged set being corrected (the rest, if any, keeps running).
 * Invariants: [onAllDone] implies [hasAllDonePage]; pages are the day's entries in plan order.
 */
data class Workout(
    val pages: List<ExercisePage>,
    val current: Int,
    val onAllDone: Boolean = false,
    val rest: RestTimer? = null,
    val doneLogs: Map<Long, List<LogRow>> = emptyMap(),
    val adjustedPages: Set<Long> = emptySet(),
    val edit: SetEdit? = null,
) {
    val allDone: Boolean get() = pages.none { it.open }

    /** The All-done page exists while no entry is open and no rest is running (§5.2). */
    val hasAllDonePage: Boolean get() = allDone && rest == null
    val openCount: Int get() = pages.count { it.open }
}

private fun ExercisePage.atTarget(): ExercisePage {
    val t = entry.target
    return copy(reps = t.reps, weight = t.weight, rir = t.rir?.coerceIn(0.0, 5.0))
}

/** The page's next-set values from [log], the newest of its logs; a unit that differs from the page's keeps the plan's value. */
internal fun ExercisePage.carriedFrom(log: LogRow?): ExercisePage {
    if (log == null) return atTarget()
    val t = entry.target
    val weight = log.weight?.takeIf { log.weightUnit == t.weightUnit } ?: t.weight
    val reps = log.reps?.takeIf { log.repsUnit == t.repsUnit } ?: t.reps
    return copy(reps = reps, weight = weight, rir = (log.rir ?: t.rir)?.coerceIn(0.0, 5.0))
}

/** Page [index]'s logs, oldest first. */
fun Workout.doneSets(index: Int): List<LogRow> =
    pages.getOrNull(index)?.let { doneLogs[it.entry.slotEntryId] }.orEmpty()

private fun byPage(day: DayPlan, logs: List<LogRow>, ids: List<Long>): Map<Long, List<LogRow>> {
    val matched = matchedSlots(day, logs)
    return ids.associateWith { id -> logs.filterIndexed { i, _ -> matched[i] == id } }
}

private fun pageOf(entry: SlotEntryPlan, logged: Int) =
    ExercisePage(entry, logged, entry.sets, null, null, null).atTarget()

private fun counts(day: DayPlan, logs: List<LogRow>): Pair<List<Int>, List<Long?>> {
    val matched = matchedSlots(day, logs)
    val per = day.entries.map { e -> matched.count { it == e.slotEntryId } }
    return per to matched
}

/** §5.1 "At start". */
fun startWorkout(day: DayPlan, logs: List<LogRow>): Workout {
    val (per, matched) = counts(day, logs)
    val done = byPage(day, logs, day.entries.map { it.slotEntryId })
    val pages = day.entries.mapIndexed { i, e -> pageOf(e, per[i]).carriedFrom(done.getValue(e.slotEntryId).lastOrNull()) }
    val lastSlot = matched.lastOrNull { it != null }
    val last = day.entries.indexOfFirst { it.slotEntryId == lastSlot }.takeIf { lastSlot != null && it >= 0 }
    val w = Workout(pages, 0, doneLogs = done)
    if (pages.isEmpty()) return w.copy(onAllDone = true)
    if (w.allDone) return w.copy(current = last ?: pages.lastIndex, onAllDone = true)
    val firstOpen = pages.indexOfFirst { it.open }
    val cur = when {
        last == null -> firstOpen
        pages[last].open -> last
        else -> w.forwardFrom(last) ?: firstOpen
    }
    return w.copy(current = cur)
}

/** The logs changed: counts, value resets, §5.3 cases 2 to 4. */
fun Workout.withLogs(day: DayPlan, logs: List<LogRow>): Workout {
    if (pages.isEmpty()) return this
    // Counted per page by its own entry id, so a day that no longer matches the pages cannot misindex.
    val done = byPage(day, logs, pages.map { it.entry.slotEntryId })
    val carried = mutableSetOf<Long>()
    val newPages = pages.map { p ->
        val own = done.getValue(p.entry.slotEntryId)
        if (own.size == p.logged) p else { carried += p.entry.slotEntryId; p.copy(logged = own.size).carriedFrom(own.lastOrNull()) }
    }
    // The edited row is gone, changed unit or is no longer editable on its page: the edit closes.
    val keptEdit = edit?.takeIf { e ->
        val row = done[e.slotEntryId]?.firstOrNull { it.id == e.logId }
        val page = pages.firstOrNull { it.entry.slotEntryId == e.slotEntryId }
        row != null && page != null && row.weightUnit == e.original.weightUnit && row.repsUnit == e.original.repsUnit &&
            row.editableOn(page.entry.target)
    }
    val w = copy(pages = newPages, doneLogs = done, adjustedPages = adjustedPages - carried, edit = keptEdit)
    if (rest != null) return w
    val wasOpen = pages[current].open
    if (onAllDone) {
        return if (!w.allDone) w.copy(current = newPages.indexOfFirst { it.open }, onAllDone = false) else w
    }
    if (wasOpen && !newPages[current].open) {
        val f = w.forwardFrom(current)
        return if (f == null) w.copy(onAllDone = true) else w.copy(current = f)
    }
    if (!allDone && w.allDone) return w.copy(onAllDone = true)
    return w
}

/** The pager settled on page [index] (§5.2); pages.size = All-done. */
fun Workout.select(index: Int): Workout = when {
    index in pages.indices -> copy(current = index, onAllDone = false)
    index == pages.size && hasAllDonePage -> copy(onAllDone = true)
    else -> this
}

/** An adjuster or the crown (§4.2). */
fun Workout.adjusted(field: Field, steps: Int): Workout {
    if (steps == 0 || rest != null || onAllDone || pages.isEmpty()) return this
    val p = pages[current]
    if (!p.open) return this
    val np = when (field) {
        Field.REPS -> p.copy(reps = ((p.reps ?: 0.0) + steps).coerceAtLeast(0.0))
        Field.WEIGHT -> p.copy(weight = ((p.weight ?: 0.0) + steps * weightStep(p.entry.target.weightUnit)).coerceAtLeast(0.0))
        Field.RIR -> p.copy(rir = ((p.rir ?: 0.0) + steps).coerceIn(0.0, 5.0))
    }
    if (np == p) return this
    return copy(pages = pages.toMutableList().also { it[current] = np }, adjustedPages = adjustedPages + p.entry.slotEntryId)
}

/** §5.4. */
fun Workout.addSet(): Workout {
    if (rest != null || pages.isEmpty()) return this
    val p = pages[current]
    val id = p.entry.slotEntryId
    val raised = p.copy(sets = maxOf(p.sets, p.logged) + 1).let { if (p.open) it else it.carriedFrom(doneLogs[id]?.lastOrNull()) }
    return copy(
        pages = pages.toMutableList().also { it[current] = raised },
        onAllDone = false,
        adjustedPages = if (p.open) adjustedPages else adjustedPages - id,
    )
}

/** A set was logged: the rest runs. */
fun Workout.resting(timer: RestTimer): Workout = copy(rest = timer, onAllDone = false)

/** §5.3 case 1 (ended or skipped). */
fun Workout.restEnded(): Workout {
    if (rest == null) return this
    val ended = copy(rest = null)
    val n = ended.nextFrom(current)
    return if (n == null) ended.copy(onAllDone = true) else ended.copy(current = n)
}

/** The app was opened again: the All-done page when it exists (§5.2). */
fun Workout.reopened(): Workout = if (hasAllDonePage) copy(onAllDone = true) else this

/** The forward rule; null = nothing open. */
fun Workout.forwardFrom(index: Int): Int? =
    pages.indices.firstOrNull { it > index && pages[it].open } ?: pages.indices.firstOrNull { pages[it].open }

/** What page [index]'s "Next" lines point at; null = finish. */
fun Workout.nextFrom(index: Int): Int? =
    if (pages.isEmpty()) null else if (pages.getOrNull(index)?.open == true) index else forwardFrom(index)

/** §5.5. */
fun finishConfirmLabel(openCount: Int): String =
    if (openCount > 0) "$openCount not done · tap again" else "Tap again to finish"
