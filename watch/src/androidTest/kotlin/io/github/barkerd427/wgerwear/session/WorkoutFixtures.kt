package io.github.barkerd427.wgerwear.session

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.barkerd427.wgerwear.core.model.DayPlan
import org.junit.Assert.assertTrue
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.resting
import io.github.barkerd427.wgerwear.core.session.startWorkout
import io.github.barkerd427.wgerwear.core.sync.LogRow
import java.time.Instant
import java.time.LocalDate

/** Invented exercises of [FIXTURE_DAY], by exercise id. */
val NAMES = mapOf(1001L to "Bench press", 1002L to "Seated cable row", 1003L to "Overhead press")

/** Invented exercises of [longDay], by exercise id. */
val LONG_DAY_NAMES: Map<Long, String> =
    listOf("Back squat", "Romanian deadlift", "Walking lunge", "Leg press", "Calf raise", "Lat pulldown", "Face pull", "Biceps curl", "Triceps pushdown", "Plank", "Hip thrust", "Chin-up")
        .mapIndexed { i, n -> 2001L + i to n }.toMap()

/** A 40-character exercise name: the longest the face is checked with. */
const val LONG_NAME = "Alternating single-arm kettlebell swings"

private fun entry(slot: Long, exercise: Long, sets: Int, reps: Double, weight: Double) =
    SlotEntryPlan(slot, exercise, slot.toInt(), "normal", sets, SetTarget(reps, 1, weight, null, 2, 2.0, 120), "")

private fun day(entries: List<SlotEntryPlan>) =
    DayPlan(1, 1, 1, LocalDate.of(2026, 1, 5), "Push A", false, "", entries)

/** Slot entries 1, 2, 3 (exercises 1001, 1002, 1003), in lb: Bench press 3 × 10 × 135, Seated cable row 3 × 12 × 90, Overhead press 3 × 8 × 65; each RIR 2, rest 120 s. */
val FIXTURE_DAY: DayPlan = day(listOf(entry(1, 1001, 3, 10.0, 135.0), entry(2, 1002, 3, 12.0, 90.0), entry(3, 1003, 3, 8.0, 65.0)))

private fun logsFor(day: DayPlan, logged: IntArray): List<LogRow> {
    var n = 0
    return logged.withIndex().flatMap { (i, count) ->
        val e = day.entries[i]
        List(count) {
            n++
            LogRow(
                "log-$n", e.slotEntryId, e.exerciseId, e.target.reps, e.target.weight, e.target.rir, Instant.EPOCH.plusSeconds(n.toLong()),
                weightUnit = e.target.weightUnit, repsUnit = e.target.repsUnit,
            )
        }
    }
}

/** A phone-written row of page 1 (slot entry 2, Seated cable row) in kg: 12 × 40 kg, RIR 2. */
fun phoneKgRow(): LogRow = LogRow("phone-kg", 2, 1002, 12.0, 40.0, 2.0, Instant.EPOCH.plusSeconds(99), weightUnit = 1)

/** [logged] logs per exercise of [FIXTURE_DAY], oldest first, exercise by exercise. */
fun fixtureLogs(vararg logged: Int): List<LogRow> = logsFor(FIXTURE_DAY, logged)

/** [FIXTURE_DAY] with [logged] sets per exercise, on exercise [current]'s page: no rest, not on the All-done page. */
fun workout(vararg logged: Int, current: Int = 0): Workout =
    startWorkout(FIXTURE_DAY, fixtureLogs(*logged)).copy(current = current, onAllDone = false)

/** [entries] exercises of 3 sets (10 × 135 lb; exercises 2001 on, named in [LONG_DAY_NAMES]); [logged] for the first ones, the others 0. */
fun longDay(entries: Int, current: Int, vararg logged: Int): Workout {
    val d = day((1..entries).map { entry(it.toLong(), 2000L + it, 3, 10.0, 135.0) })
    return startWorkout(d, logsFor(d, logged)).copy(current = current, onAllDone = false)
}

/** [FIXTURE_DAY] on its first page with the exercise named [LONG_NAME] in [longNames] and 1002.5 lb to lift. */
fun heavyWorkout(): Workout {
    val w = workout(0, 0, 0)
    return w.copy(pages = w.pages.toMutableList().also { it[0] = it[0].copy(weight = 1002.5) })
}

/** [NAMES] with exercise 1001 renamed [LONG_NAME]. */
val longNames: Map<Long, String> = NAMES + (1001L to LONG_NAME)

/**
 * [FIXTURE_DAY] resting on its finished first page (2:00, clock at 0); next is exercise 1002, named [LONG_NAME] in
 * [restLongNames], at its set 10 of 12, 100 × 10000 lb: both "Next" lines longer than the face.
 */
fun restLongWorkout(): Workout {
    val w = workout(3, 0, 0)
    val next = w.pages[1].copy(logged = 9, sets = 12, reps = 100.0, weight = 10000.0)
    return w.copy(pages = w.pages.toMutableList().also { it[1] = next }).resting(RestTimer(120_000, 120, false))
}

/** The second "Next" line of [restLongWorkout]. */
const val REST_LONG_SECOND = "set 10 / 12 · 100 × 10000 lb"

/** [NAMES] with exercise 1002 renamed [LONG_NAME]. */
val restLongNames: Map<Long, String> = NAMES + (1002L to LONG_NAME)

/**
 * How tall Log and Skip are on a 192 dp screen at the largest font: 37 dp, about 11 dp short of the 48 dp touch
 * minimum (an open question for the owner; at the default font they are 48 dp). The shortfall comes from the face's
 * four small text lines, which grow with the font (12 sp is 14.9 dp at 1.24 on wear36, API 36). The big number does
 * not: from API 34 font scaling is non-linear and a display-size numeral stays the same at 1.24 (30 sp is 30 dp), so
 * its cap at the default size only saves space on API 30–33.
 */
val FACE_BUTTON_FLOOR_SMALL_LARGEST: Dp = 37.dp

/** The button labelled [label] is at least [minHeight] tall and its label's box lies inside the button's. */
fun ComposeContentTestRule.assertLabelInsideButton(label: String, minHeight: Dp) {
    val button = onNode(hasText(label) and hasClickAction()).assertHeightIsAtLeast(minHeight)
    val b = button.getUnclippedBoundsInRoot()
    val t = onNode(hasText(label) and !hasClickAction() and SemanticsMatcher("in a button") { n ->
        generateSequence(n.parent) { it.parent }.any { it.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) }
    }, useUnmergedTree = true).getUnclippedBoundsInRoot()
    assertTrue("\"$label\" $t inside its button $b", t.left >= b.left && t.top >= b.top && t.right <= b.right && t.bottom <= b.bottom)
}
