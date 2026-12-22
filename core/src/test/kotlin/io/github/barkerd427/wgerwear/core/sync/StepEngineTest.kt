package io.github.barkerd427.wgerwear.core.sync

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.model.target
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.github.barkerd427.wgerwear.core.uuid.uuid7Tagged
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepEngineTest {
    private val t0 = Instant.parse("2026-11-01T22:00:00Z")

    private fun e(slot: Long, exercise: Long, sets: Int) =
        SlotEntryPlan(slot, exercise, slot.toInt(), "normal", sets, target(), "")

    private fun day(vararg entries: SlotEntryPlan) =
        DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push", false, "", entries.toList())

    private var n = 0L
    private fun log(slot: Long?, exercise: Long, tagged: Boolean = true): LogRow {
        val at = t0.plusSeconds(60 * ++n)
        val id = if (tagged) uuid7Tagged(at.toEpochMilli()) else uuid7(at.toEpochMilli())
        return LogRow(id, slot, exercise, 8.0, 60.0, 2.0, at)
    }

    private val bench = e(1, 73, 3)
    private val squat = e(2, 615, 2)

    @Test
    fun countsBySlotEntry() {
        val d = day(bench, squat)
        assertEquals(Step(bench, 1, 3), currentStep(d, emptyList()))
        assertEquals(Step(bench, 3, 3), currentStep(d, listOf(log(1, 73), log(1, 73))))
        assertEquals(Step(squat, 1, 2), currentStep(d, listOf(log(1, 73), log(1, 73), log(1, 73))))
        // A later entry already done does not hide an earlier unfinished one.
        assertEquals(Step(bench, 2, 3), currentStep(d, listOf(log(1, 73), log(2, 615), log(2, 615))))
        // A log for a slot entry that is not in this day counts for nothing.
        assertEquals(Step(bench, 1, 3), currentStep(d, listOf(log(999, 73))))
    }

    @Test
    fun fallsBackToExerciseIdOnlyWhenUnique() {
        val benchAgain = e(3, 73, 1)
        val d = day(e(1, 73, 1), e(2, 615, 1), benchAgain)
        // No slot entry, exercise unique in the day -> counts for that entry.
        assertEquals(Step(d.entries[0], 1, 1), currentStep(d, listOf(log(null, 615))))
        assertEquals(Step(benchAgain, 1, 1), currentStep(d, listOf(log(1, 73), log(null, 615))))
        // No slot entry and the exercise appears twice -> ambiguous, not counted.
        assertEquals(Step(benchAgain, 1, 1), currentStep(d, listOf(log(1, 73), log(null, 73), log(null, 615))))
    }

    @Test
    fun doneReturnsNull() {
        val d = day(bench, squat)
        assertNull(currentStep(d, List(3) { log(1, 73) } + List(2) { log(2, 615) }))
        // Extra sets beyond the plan are still done.
        assertNull(currentStep(d, List(4) { log(1, 73) } + List(2) { log(null, 615) }))
        assertNull(currentStep(day(), emptyList()))
    }

    @Test
    fun untaggedPhoneLogsCountTheSame() {
        val d = day(bench, squat)
        val watch = listOf(log(1, 73), log(1, 73), log(1, 73), log(2, 615))
        val phone = listOf(log(1, 73, tagged = false), log(1, 73, tagged = false), log(1, 73, tagged = false), log(2, 615, tagged = false))
        val mixed = listOf(watch[0], phone[1], watch[2], phone[3])
        assertEquals(Step(squat, 2, 2), currentStep(d, watch))
        assertEquals(currentStep(d, watch), currentStep(d, phone))
        assertEquals(currentStep(d, watch), currentStep(d, mixed))
    }

    @Test
    fun matchedSlotsFollowTheCountingRule() {
        val d = day(bench, squat, e(3, 73, 1))   // exercise 73 is in two entries (slots 1 and 3), exercise 615 in one (slot 2)
        assertEquals(listOf(1L, 2L, null, null, 2L), matchedSlots(d, listOf(log(1, 73), log(2, 615), log(999, 73), log(null, 73), log(null, 615))))
    }
}
