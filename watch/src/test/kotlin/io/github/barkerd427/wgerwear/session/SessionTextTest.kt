package io.github.barkerd427.wgerwear.session

import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.session.ExercisePage
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.adjusted
import io.github.barkerd427.wgerwear.core.session.startWorkout
import io.github.barkerd427.wgerwear.core.sync.LogRow
import java.time.Instant
import java.time.LocalDate
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.session.DotFill.DONE
import io.github.barkerd427.wgerwear.session.DotFill.NONE
import io.github.barkerd427.wgerwear.session.DotFill.PARTLY
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionTextTest {
    /** A page in lb (unit 2) unless [unit] says otherwise; reps, weight and RIR are the target and the values Log writes. */
    private fun page(
        logged: Int = 0,
        sets: Int = 3,
        reps: Double? = 10.0,
        weight: Double? = 135.0,
        unit: Int = 2,
        repsUnit: Int = 1,
    ) = ExercisePage(
        SlotEntryPlan(1, 1001, 0, "normal", sets, SetTarget(reps, repsUnit, weight, null, unit, 2.0, 120), ""),
        logged, sets, reps, weight, 2.0,
    )

    @Test fun heartRate() {
        assertEquals("♥ 112", hrText(HrDisplay.Fresh(112)))
        assertEquals("♥ –", hrText(HrDisplay.Waiting))
        assertEquals("♥ off", hrText(HrDisplay.Off))
    }

    @Test fun heartRateFreshnessAndAvailability() {
        assertEquals("♥ 112 · old", hrText(HrDisplay.Stale(112)))
        assertEquals("♥ not on wrist", hrText(HrDisplay.OffWrist))
        assertEquals("♥ no signal", hrText(HrDisplay.NoSignal))
        assertEquals("♥ 112 bpm", hrLine(HrDisplay.Fresh(112)))
        assertEquals("♥ 112 bpm · old", hrLine(HrDisplay.Stale(112)))
        assertEquals("♥ – bpm", hrLine(HrDisplay.Waiting))
        assertEquals(HR_OFF, hrLine(HrDisplay.Off))
        assertEquals("♥ not on wrist", hrLine(HrDisplay.OffWrist))
        assertEquals("♥ no signal", hrLine(HrDisplay.NoSignal))
        assertEquals("Heart rate 112, more than 15 seconds old", hrDescription(HrDisplay.Stale(112)))
        assertEquals("Heart rate: watch not on wrist", hrDescription(HrDisplay.OffWrist))
        assertEquals("Heart rate: sensor has no reading", hrDescription(HrDisplay.NoSignal))
    }

    @Test fun setCount() = assertEquals("Set 2 / 3", setCountText(page(logged = 1, sets = 3)))

    @Test fun bigNumberAndUnitLine() {
        assertEquals("10", bigNumber(page()))
        assertEquals("reps · 135 lb", unitLine(page()))
        assertEquals("–", bigNumber(page(reps = null)))
        assertEquals("reps", unitLine(page(weight = null)))
        assertEquals("min", unitLine(page(repsUnit = 4, weight = null)))
        assertEquals("reps · 62.5 kg", unitLine(page(weight = 62.5, unit = 1)))
    }

    @Test fun target() {
        assertEquals("Target 10 reps · 135 lb · RIR 2", targetLine(page().entry.target))
        assertEquals("No target", targetLine(SetTarget(null, 1, null, null, 2, null, null)))
    }

    @Test fun sets() {
        assertEquals("3 sets", setsLine(3))
        assertEquals("1 set", setsLine(1))
        assertEquals("0 sets", setsLine(0))
    }

    @Test fun dotsShowDonePartlyNotStartedAndCurrent() {
        // pages: done (3/3), open with 1 logged and current, open with none, a zero-set entry
        val w = Workout(listOf(page(logged = 3), page(logged = 1), page(), page(sets = 0)), current = 1)
        assertEquals(listOf(Dot(DONE, false), Dot(PARTLY, true), Dot(NONE, false), Dot(DONE, false)), dots(w))
        assertEquals("Exercise 2 of 4: done, partly done (current), not started, done", dotsDescription(w))
    }

    @Test fun position() = assertEquals("3 / 12", positionText(Workout(List(12) { page() }, current = 2)))

    @Test fun restLabels() {
        assertEquals("Rest", restLabel(RestTimer(0, 120, false)))
        assertEquals("Rest (default)", restLabel(RestTimer(0, 90, true)))
    }

    @Test fun setValueForms() {
        assertEquals("10 × 135 lb", setValues(page()))
        assertEquals("10 reps", setValues(page(weight = null)))
        assertEquals("20 min", setValues(page(reps = 20.0, repsUnit = 4, weight = null)))
        assertEquals("– × 135 lb", setValues(page(reps = null)))
        assertEquals("–", setValues(page(reps = null, weight = null)))
    }

    private val names = mapOf(1001L to "Bench press", 1002L to "Seated cable row", 1003L to "Overhead press")

    private fun entry(slot: Long, sets: Int, reps: Double, weight: Double) =
        SlotEntryPlan(slot, 1000 + slot, slot.toInt(), "normal", sets, SetTarget(reps, 1, weight, null, 2, 2.0, 120), "")

    /** Bench press 3 x 10 x 135, Seated cable row 3 x 12 x 90, Overhead press 3 x 8 x 65, in lb; [logged] logs per exercise. */
    private fun day(vararg logged: Int): Workout {
        val d = DayPlan(1, 1, 1, LocalDate.of(2026, 1, 5), "Push A", false, "", listOf(entry(1, 3, 10.0, 135.0), entry(2, 3, 12.0, 90.0), entry(3, 3, 8.0, 65.0)))
        var n = 0
        val logs = logged.withIndex().flatMap { (i, c) ->
            val e = d.entries[i]
            List(c) { n++; LogRow("log-$n", e.slotEntryId, e.exerciseId, e.target.reps, e.target.weight, e.target.rir, Instant.EPOCH.plusSeconds(n.toLong())) }
        }
        return startWorkout(d, logs).copy(current = 0, onAllDone = false)
    }

    @Test fun nextLinesForTheOwnExerciseAnotherOneAndTheEnd() {
        val own = day(2, 0, 0)
        val benchDone = day(3, 0, 0)
        val allDone = day(3, 3, 3)
        assertEquals(NextLines("Next: set 3 / 3", "10 × 135 lb"), nextLines(own, 0, names))
        assertEquals(NextLines("Seated cable row", "set 1 / 3 · 12 × 90 lb"), nextLines(benchDone, 0, names))
        assertEquals(NextLines("Exercise", "set 1 / 3 · 12 × 90 lb"), nextLines(benchDone, 0, emptyMap()))
        assertEquals(NextLines("Exercise", "set 1 / 3 · 12 × 90 lb"), nextLines(benchDone, 0, mapOf(1002L to "")))
        assertEquals(NextLines("Next: finish", null), nextLines(allDone, 1, names))
    }

    @Test fun nextLinesUseTheKeptAdjustedValues() {
        val own = day(2, 0, 0).adjusted(Field.WEIGHT, 1)
        assertEquals(NextLines("Next: set 3 / 3", "10 × 140 lb"), nextLines(own, 0, names))
    }

    @Test fun descriptionsForScreenReaders() {
        assertEquals("Heart rate 112", hrDescription(HrDisplay.Fresh(112)))
        assertEquals("Heart rate, no reading", hrDescription(HrDisplay.Waiting))
        assertEquals("Heart rate off", hrDescription(HrDisplay.Off))
        assertEquals("Decrease weight", adjustDescription(Field.WEIGHT, -1))
        assertEquals("Increase reps", adjustDescription(Field.REPS, 1))
        assertEquals("Increase RIR", adjustDescription(Field.RIR, 1))
    }

    @Test fun doneSetsCopy() {
        assertEquals("▲1", doneSetsHint(1)); assertEquals("▲2", doneSetsHint(2))
        assertEquals("1 set done above", doneSetsDescription(1)); assertEquals("2 sets done above", doneSetsDescription(2))
        val t = SetTarget(10.0, 1, 135.0, null, 2, 2.0, 120)
        assertEquals("✓ Set 1 · 8 × 165 lb", doneSetText(1, LogRow("a", 1, 1, 8.0, 165.0, 2.0, Instant.EPOCH, 2), t))
        assertEquals("✓ Set 2 · 12 × 40 kg", doneSetText(2, LogRow("b", 1, 1, 12.0, 40.0, null, Instant.EPOCH, 1), t))
        assertEquals("✓ Set 3 · 8 reps", doneSetText(3, LogRow("c", 1, 1, 8.0, null, null, Instant.EPOCH, null), t))
        assertEquals("✓ Set 4 · –", doneSetText(4, LogRow("d", 1, 1, null, null, null, Instant.EPOCH, null), t))
        assertEquals("✓ Set 5 · 12 × 40", doneSetText(5, LogRow("e", 1, 1, 12.0, 40.0, null, Instant.EPOCH, 3), t)) // unknown unit: no label
        assertEquals("✓ Set 6 · 12 × 40", doneSetText(6, LogRow("f", 1, 1, 12.0, 40.0, null, Instant.EPOCH, null), t)) // no unit: no label
    }
}
