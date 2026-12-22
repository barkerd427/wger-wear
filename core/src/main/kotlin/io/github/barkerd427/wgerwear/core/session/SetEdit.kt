package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.KG_UNIT
import io.github.barkerd427.wgerwear.core.model.LB_UNIT
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.weightStep
import io.github.barkerd427.wgerwear.core.sync.LogChange
import io.github.barkerd427.wgerwear.core.sync.LogRow

/**
 * The draft of a logged set being corrected: row [logId] of page [slotEntryId], shown as set [setNumber]
 * (1-based among the page's logs). [original]: the row as it was opened. [reps], [weight], [rir]: the
 * draft. [saving]: a Save runs; the draft no longer changes and cannot be cancelled.
 */
data class SetEdit(
    val slotEntryId: Long,
    val logId: String,
    val setNumber: Int,
    val original: LogRow,
    val reps: Double?,
    val weight: Double?,
    val rir: Double?,
    val saving: Boolean = false,
)

/** Only a pound or kilogram row's weight changes; a row with no weight and no unit edits reps and RIR only. */
val SetEdit.weightEditable: Boolean get() = original.weightUnit.let { it == LB_UNIT || it == KG_UNIT }

/**
 * A row can be opened on a page with [target]: same reps unit, and a pound or kilogram row whose unit is the page's
 * weight unit, or a row with no weight and no unit. Any other unit stays read-only.
 */
fun LogRow.editableOn(target: SetTarget): Boolean =
    repsUnit == target.repsUnit &&
        (((weightUnit == LB_UNIT || weightUnit == KG_UNIT) && weightUnit == target.weightUnit) || (weightUnit == null && weight == null))

/** The fields of the draft that differ from [SetEdit.original]; null when none does. */
fun SetEdit.logChange(): LogChange? = LogChange(
    reps = reps.takeIf { it != original.reps },
    weight = weight.takeIf { it != original.weight },
    rir = rir.takeIf { it != original.rir },
).takeUnless { it.isEmpty }

/** Opens row [logId] of page [page] for editing; a no-op unless it is one of that page's logs and editable there. */
fun Workout.openEdit(page: Int, logId: String): Workout {
    if (edit?.saving == true) return this
    val p = pages.getOrNull(page) ?: return this
    val rows = doneSets(page)
    val i = rows.indexOfFirst { it.id == logId }
    if (i < 0) return this
    val row = rows[i]
    if (!row.editableOn(p.entry.target)) return this
    return copy(edit = SetEdit(p.entry.slotEntryId, row.id, i + 1, row, row.reps, row.weight, row.rir))
}

/** An edit adjuster: the row's own weight step (5 lb, 2.5 kg) and the page's bounds; a no-op while saving. */
fun Workout.editAdjusted(field: Field, steps: Int): Workout {
    val e = edit ?: return this
    if (steps == 0 || e.saving) return this
    val ne = when (field) {
        Field.REPS -> e.copy(reps = ((e.reps ?: 0.0) + steps).coerceAtLeast(0.0))
        Field.WEIGHT ->
            if (!e.weightEditable) e else e.copy(weight = ((e.weight ?: 0.0) + steps * weightStep(e.original.weightUnit)).coerceAtLeast(0.0))
        Field.RIR -> e.copy(rir = ((e.rir ?: 0.0) + steps).coerceIn(0.0, 5.0))
    }
    return if (ne == e) this else copy(edit = ne)
}

/** A Save started: the draft is frozen. */
fun Workout.editSaving(): Workout = edit?.let { copy(edit = it.copy(saving = true)) } ?: this

/** Leaves the edit of row [logId]; another row's edit stays. */
fun Workout.editClosed(logId: String): Workout = if (edit?.logId == logId) copy(edit = null) else this

/**
 * Row [logId] was saved and [logs] read back: the edit of that row closes, and when it is a page's newest
 * log and that page was not adjusted since its last carry, the page carries from it again.
 */
fun Workout.afterSave(day: DayPlan, logs: List<LogRow>, logId: String): Workout {
    val w = withLogs(day, logs).let { if (it.edit?.logId == logId) it.copy(edit = null) else it }
    val i = w.pages.indexOfFirst { w.doneLogs[it.entry.slotEntryId]?.lastOrNull()?.id == logId }
    if (i < 0 || w.pages[i].entry.slotEntryId in w.adjustedPages) return w
    return w.copy(pages = w.pages.toMutableList().also { it[i] = it[i].carriedFrom(w.doneLogs.getValue(it[i].entry.slotEntryId).last()) })
}
