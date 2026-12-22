package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.sync.LogChange
import io.github.barkerd427.wgerwear.core.sync.LogRow
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The edit draft of a logged set (pure). Helpers are private copies of [WorkoutTest]'s. */
class SetEditTest {
    private fun entry(id: Long, sets: Int = 3, reps: Double? = 10.0, weight: Double? = 135.0, unit: Int? = 2, rir: Double? = 2.0) =
        SlotEntryPlan(id, id + 1000, 0, "normal", sets, SetTarget(reps, 1, weight, null, unit, rir, 120), "")
    private fun day(vararg e: SlotEntryPlan) = DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push A", false, "", e.toList())
    private var n = 0L
    private fun log(
        slot: Long?, exercise: Long = (slot ?: 0) + 1000, reps: Double? = 10.0, weight: Double? = 135.0, rir: Double? = 2.0,
        unit: Int? = 2, repsUnit: Int? = 1,
    ) = LogRow("l${n++}", slot, exercise, reps, weight, rir, Instant.EPOCH.plusSeconds(n), unit, repsUnit)
    private val a = entry(1); private val b = entry(2, sets = 2); private val c = entry(3)
    private val d = day(a, b, c)
    private val timer = RestTimer(120_000, 120, false)

    private val kgEntry = entry(1, weight = 60.0, unit = 1)
    private val kgDay = day(kgEntry)

    @Test fun openingStartsAtTheRowsValuesAndNumbersTheSet() {
        val first = log(1)                                       // built first: log() stamps increasing times, so construction order is time order
        val row = log(1, reps = 7.0, weight = 150.0, rir = 4.0)
        val w = startWorkout(d, listOf(first, row)).adjusted(Field.WEIGHT, -2).adjusted(Field.REPS, 3)   // carried to 7 × 150, then adjusted: the open set is 10 × 140
        assertEquals(SetEdit(1, row.id, 2, row, 7.0, 150.0, 4.0), w.openEdit(0, row.id).edit)            // the row's values, not the page's
    }

    @Test fun aRowInAnotherUnitCannotBeOpened() {
        val row = log(1, weight = 60.0, unit = 1)
        val w = startWorkout(d, listOf(row))
        assertSame(w, w.openEdit(0, row.id))
    }

    @Test fun aRowInAnotherRepsUnitCannotBeOpened() {
        val row = log(1, repsUnit = 4)
        val w = startWorkout(d, listOf(row))
        assertSame(w, w.openEdit(0, row.id))
    }

    @Test fun anLbRowOnAKgPageCannotBeOpened() {
        val row = log(1, weight = 135.0, unit = 2)
        val w = startWorkout(kgDay, listOf(row))
        assertSame(w, w.openEdit(0, row.id))
    }

    @Test fun aKgRowOnAKgPageOpensAndStepsByTwoAndAHalf() {
        val row = log(1, weight = 60.0, unit = 1)
        val w = startWorkout(kgDay, listOf(row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        assertTrue(w.edit!!.weightEditable)
        assertEquals(62.5, w.editAdjusted(Field.WEIGHT, 1).edit?.weight)
    }

    @Test fun aKgRowOnAnLbPageCannotBeOpened() {
        val row = log(1, weight = 60.0, unit = 1)
        val w = startWorkout(d, listOf(row))
        assertSame(w, w.openEdit(0, row.id))
    }

    @Test fun aKgRowWithNoWeightOpensAndStepsFromZero() {
        val row = log(1, weight = null, unit = 1)
        val w = startWorkout(kgDay, listOf(row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        assertEquals(2.5, w.editAdjusted(Field.WEIGHT, 1).edit?.weight)
    }

    @Test fun anLbEditStillStepsByFive() {
        val row = log(1, weight = 135.0, unit = 2)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        assertEquals(140.0, w.editAdjusted(Field.WEIGHT, 1).edit?.weight)
    }

    @Test fun aRowInAnUnknownUnitStaysReadOnly() {
        val row = log(1, weight = 60.0, unit = 3)
        val w = startWorkout(day(entry(1, weight = 60.0, unit = 3)), listOf(row))
        assertSame(w, w.openEdit(0, row.id))
    }

    @Test fun aUnitlessRowOnAKgPageOpensForRepsAndRir() {
        val row = log(1, reps = 8.0, weight = null, rir = 2.0, unit = null)
        val w = startWorkout(kgDay, listOf(row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        val e = w.editAdjusted(Field.WEIGHT, 1).editAdjusted(Field.REPS, 1).editAdjusted(Field.RIR, 1).edit
        assertNull(e?.weight)
        assertEquals(9.0, e?.reps)
        assertEquals(3.0, e?.rir)
    }

    @Test fun aRowOfAnotherPageCannotBeOpenedFromThisOne() {
        val row = log(1)
        val w = startWorkout(d, listOf(row))
        assertSame(w, w.openEdit(1, row.id))
    }

    @Test fun editStepsFollowThePagesAdjusters() {
        val row = log(1, reps = 10.0, weight = 135.0, rir = 2.0)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        assertEquals(140.0, w.editAdjusted(Field.WEIGHT, 1).edit?.weight)
        assertEquals(0.0, w.editAdjusted(Field.REPS, -20).edit?.reps)
        assertEquals(5.0, w.editAdjusted(Field.RIR, 9).edit?.rir)
    }

    @Test fun theDraftNeverBecomesEmpty() {
        val row = log(1, reps = null)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id).editAdjusted(Field.REPS, 1)
        assertEquals(1.0, w.edit?.reps)
        assertEquals(0.0, w.editAdjusted(Field.REPS, -5).edit?.reps)
    }

    @Test fun adjustingIsIgnoredWhileSaving() {
        val row = log(1)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id).editSaving()
        assertTrue(w.edit?.saving == true)
        assertEquals(w.edit, w.editAdjusted(Field.REPS, 1).edit)
    }

    @Test fun aSaveOrCloseClearsOnlyItsOwnEdit() {
        val rowA = log(1)
        val rowB = log(1)
        val logs = listOf(rowA, rowB)
        val w = startWorkout(d, logs).openEdit(0, rowB.id)
        assertNotNull(w.edit)
        assertEquals(w.edit, w.afterSave(d, logs, rowA.id).edit)
        assertEquals(w.edit, w.editClosed(rowA.id).edit)
        assertNull(w.editClosed(rowB.id).edit)
    }

    @Test fun aUnitlessRowOpensButItsWeightCannotChange() {
        val row = log(1, reps = 8.0, weight = null, rir = 2.0, unit = null)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        val e = checkNotNull(w.editAdjusted(Field.WEIGHT, 3).editAdjusted(Field.REPS, 1).editAdjusted(Field.RIR, -1).edit)
        assertFalse(e.weightEditable)
        assertNull(e.weight)
        assertEquals(9.0, e.reps)
        assertEquals(1.0, e.rir)
        assertEquals(LogChange(reps = 9.0, rir = 1.0), e.logChange())
    }

    @Test fun logChangeHasOnlyTheChangedFields() {
        val row = log(1, reps = 10.0, weight = 135.0)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        val changed = w.editAdjusted(Field.WEIGHT, 1).editAdjusted(Field.WEIGHT, -1).editAdjusted(Field.REPS, 1)
        assertEquals(LogChange(reps = 11.0), changed.edit?.logChange())
        assertNull(w.editAdjusted(Field.WEIGHT, 1).editAdjusted(Field.WEIGHT, -1).edit?.logChange())
    }

    @Test fun aDeletedRowClosesTheEdit() {
        val keep = log(1)
        val row = log(1)
        val w = startWorkout(d, listOf(keep, row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        assertNull(w.withLogs(d, listOf(keep)).edit)
    }

    @Test fun aDeletedRowDuringARestClosesTheEdit() {
        val keep = log(1)
        val row = log(1)
        val w = startWorkout(d, listOf(keep, row)).openEdit(0, row.id).resting(timer)
        assertNotNull(w.edit)
        val after = w.withLogs(d, listOf(keep))
        assertNull(after.edit)
        assertEquals(timer, after.rest)
    }

    @Test fun aUnitChangeClosesTheEdit() {
        val row = log(1)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        assertNull(w.withLogs(d, listOf(row.copy(weightUnit = 1))).edit)
    }

    @Test fun aPhoneLogKeepsTheEditOpen() {
        val row = log(1)
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        assertNotNull(w.edit)
        assertEquals(w.edit, w.withLogs(d, listOf(row, log(1))).edit)
    }

    @Test fun theRestEndKeepsTheEdit() {
        val row = log(1)
        val w = startWorkout(d, listOf(row)).resting(timer).openEdit(0, row.id)
        assertNotNull(w.edit)
        val ended = w.restEnded()
        assertEquals(w.edit, ended.edit)
        assertNull(ended.rest)
    }

    @Test fun aSaveOfTheNewestRecarriesUnlessAdjusted() {
        // newest log of page 0 saved from 135 to 145: not adjusted → page weight 145; after adjusted(WEIGHT, 1) first → page keeps 140
        val row = log(1, weight = 135.0)
        val saved = listOf(row.copy(weight = 145.0))
        val w = startWorkout(d, listOf(row)).openEdit(0, row.id)
        val plain = w.afterSave(d, saved, row.id)
        assertNull(plain.edit)
        assertEquals(145.0, plain.pages[0].weight)
        val adjusted = startWorkout(d, listOf(row)).adjusted(Field.WEIGHT, 1).openEdit(0, row.id).afterSave(d, saved, row.id)
        assertNull(adjusted.edit)
        assertEquals(140.0, adjusted.pages[0].weight)
    }

    @Test fun aSaveOfAnOlderRowLeavesTheOpenSetAlone() {
        val older = log(1, weight = 135.0)
        val newest = log(1, weight = 150.0)
        val w = startWorkout(d, listOf(older, newest)).openEdit(0, older.id)
        assertEquals(150.0, w.pages[0].weight)
        val after = w.afterSave(d, listOf(older.copy(weight = 100.0), newest), older.id)
        assertNull(after.edit)
        assertEquals(w.pages, after.pages)
    }

    @Test fun restTimerOfAnEditDuringARest() {
        val row = log(1)
        val resting = startWorkout(d, listOf(row)).resting(timer).openEdit(0, row.id)
        val edit = resting.toState()
        assertTrue("$edit", edit is SessionState.EditSet)
        assertEquals(timer, edit.restTimer())
        assertNull(SessionState.Set(startWorkout(d, listOf(row))).restTimer())
        assertNull(SessionState.IdlePrompt(edit).restTimer())
    }
}
