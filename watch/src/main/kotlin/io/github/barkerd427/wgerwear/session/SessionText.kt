package io.github.barkerd427.wgerwear.session

import io.github.barkerd427.wgerwear.core.model.KG_UNIT
import io.github.barkerd427.wgerwear.core.model.LB_UNIT
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.session.ExercisePage
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.nextFrom
import io.github.barkerd427.wgerwear.core.sync.LogRow

/** Every string of the exercise pages and their dots (spec §4), as plain functions. */

const val FINISH_WORKOUT = "Finish workout"

/** More entries than this: the dots give way to [positionText] (§4.5; at 192 dp eight dots still fit at a legible size). */
const val MAX_DOTS = 8

/**
 * "♥ 112"; "♥ 112 · old" when the sample is more than 15 s old; "♥ –" before the first reading; "♥ off"
 * without heart rate; "♥ not on wrist" and "♥ no signal" when the sensor says so.
 */
fun hrText(d: HrDisplay): String = when (d) {
    HrDisplay.Off -> "♥ off"
    HrDisplay.Waiting -> "♥ –"
    is HrDisplay.Fresh -> "♥ ${d.bpm}"
    is HrDisplay.Stale -> "♥ ${d.bpm} · old"
    HrDisplay.OffWrist -> "♥ not on wrist"
    HrDisplay.NoSignal -> "♥ no signal"
}

/** [hrText] with the unit, for the timed and recording screens ([HR_OFF] when heart rate is off). */
fun hrLine(d: HrDisplay): String = when (d) {
    HrDisplay.Off -> HR_OFF
    HrDisplay.Waiting -> "♥ – bpm"
    is HrDisplay.Fresh -> "♥ ${d.bpm} bpm"
    is HrDisplay.Stale -> "♥ ${d.bpm} bpm · old"
    HrDisplay.OffWrist -> "♥ not on wrist"
    HrDisplay.NoSignal -> "♥ no signal"
}

/** What a screen reader says for [hrText]. */
fun hrDescription(d: HrDisplay): String = when (d) {
    HrDisplay.Off -> "Heart rate off"
    HrDisplay.Waiting -> "Heart rate, no reading"
    is HrDisplay.Fresh -> "Heart rate ${d.bpm}"
    is HrDisplay.Stale -> "Heart rate ${d.bpm}, more than 15 seconds old"
    HrDisplay.OffWrist -> "Heart rate: watch not on wrist"
    HrDisplay.NoSignal -> "Heart rate: sensor has no reading"
}

/** "Decrease weight" / "Increase reps" / "Decrease RIR": the adjuster buttons' descriptions. */
fun adjustDescription(field: Field, direction: Int): String {
    val what = when (field) {
        Field.WEIGHT -> "weight"
        Field.REPS -> "reps"
        Field.RIR -> "RIR"
    }
    return (if (direction < 0) "Decrease " else "Increase ") + what
}

/** "Set 2 / 3": the next set of the page's exercise. */
fun setCountText(page: ExercisePage): String = "Set ${page.setIndex} / ${page.sets}"

/** The reps Log writes, or "–". */
fun bigNumber(page: ExercisePage): String = page.reps?.let(::fmt) ?: "–"

/** "reps · 135 lb"; the reps unit alone when the page has no weight. */
fun unitLine(page: ExercisePage): String {
    val t = page.entry.target
    val reps = repsLabel(t.repsUnit)
    return page.weight?.let { "$reps · ${fmt(it)} ${weightLabel(t.weightUnit)}" } ?: reps
}

/** "Target 10 reps · 135 lb · RIR 2", or "No target". */
fun targetLine(target: SetTarget): String {
    val parts = buildList {
        target.reps?.let { add("${fmt(it)} ${repsLabel(target.repsUnit)}") }
        target.weight?.let { add("${fmt(it)} ${weightLabel(target.weightUnit)}") }
        target.rir?.let { add("RIR ${fmt(it)}") }
    }
    return if (parts.isEmpty()) "No target" else "Target " + parts.joinToString(" · ")
}

/** "3 sets", "1 set", "0 sets". */
fun setsLine(n: Int): String = if (n == 1) "1 set" else "$n sets"

enum class DotFill { DONE, PARTLY, NONE }

data class Dot(val fill: DotFill, val current: Boolean)

private fun ExercisePage.fill(): DotFill = when {
    !open -> DotFill.DONE
    logged > 0 -> DotFill.PARTLY
    else -> DotFill.NONE
}

/** One dot per page, in plan order (§4.5). */
fun dots(w: Workout): List<Dot> = w.pages.mapIndexed { i, p -> Dot(p.fill(), i == w.current) }

/** "Exercise 2 of 3: done, partly done (current), not started". */
fun dotsDescription(w: Workout): String {
    if (w.pages.isEmpty()) return "No exercises"
    val each = dots(w).joinToString { d ->
        val s = when (d.fill) {
            DotFill.DONE -> "done"
            DotFill.PARTLY -> "partly done"
            DotFill.NONE -> "not started"
        }
        if (d.current) "$s (current)" else s
    }
    return "Exercise ${w.current + 1} of ${w.pages.size}: $each"
}

/** "3 / 12": the current exercise's position, in place of the dots past [MAX_DOTS]. */
fun positionText(w: Workout): String = "${w.current + 1} / ${w.pages.size}"

const val SKIP = "Skip"

/** m:ss */
fun clock(seconds: Long): String = "%d:%02d".format(seconds / 60, seconds % 60)

/** "Rest", or "Rest (default)" when the plan has no rest and the default runs (§4.3). */
fun restLabel(timer: RestTimer): String = if (timer.defaulted) "Rest (default)" else "Rest"

/** The set's values as the "Next" lines write them: "10 × 135 lb", "10 reps", "20 min", "– × 135 lb", "–" (§4.3). */
fun setValues(page: ExercisePage): String {
    val t = page.entry.target
    val reps = page.reps?.let(::fmt)
    val weight = page.weight?.let { "${fmt(it)} ${weightLabel(t.weightUnit)}" }
    return when {
        reps != null && weight != null -> "$reps × $weight"
        reps != null -> "$reps ${repsLabel(t.repsUnit)}"
        weight != null -> "– × $weight"
        else -> "–"
    }
}

/** The two "Next" lines of the rest face; [second] is null when nothing is open. */
data class NextLines(val first: String, val second: String?)

/** The "Next" lines of page [index] during a rest (§4.3). [names]: exercise id to name. */
fun nextLines(w: Workout, index: Int, names: Map<Long, String>): NextLines {
    val n = w.nextFrom(index) ?: return NextLines("Next: finish", null)
    val p = w.pages[n]
    val set = "${p.setIndex} / ${p.sets}"
    return if (n == index) {
        NextLines("Next: set $set", setValues(p))
    } else {
        NextLines(names[p.entry.exerciseId]?.takeIf { it.isNotEmpty() } ?: "Exercise", "set $set · ${setValues(p)}")
    }
}

/** "▲2": the time text's hint that [n] sets done so far are above the face. */
fun doneSetsHint(n: Int): String = "▲$n"

/** "1 set done above" / "2 sets done above": what a screen reader says for [doneSetsHint]. */
fun doneSetsDescription(n: Int): String = if (n == 1) "1 set done above" else "$n sets done above"

/** "✓ Set 2 · 12 × 90 lb": done set [n] of a page with [target], in the row's own units ([logValues]). */
fun doneSetText(n: Int, log: LogRow, target: SetTarget): String = "✓ Set $n · ${logValues(log, target)}"

/**
 * [setValues]'s rules over [log]'s own values: "12 × 90 lb", "8 reps", "12 min", "– × 40 kg", "–". The weight's label
 * comes from the row's unit alone (lb for 2, kg for 1, none for any other unit or none); the reps' label from the
 * row's reps unit. [target] does not label either: a row in another unit than the page's reads as it was logged.
 */
@Suppress("UNUSED_PARAMETER")
fun logValues(log: LogRow, target: SetTarget): String {
    val reps = log.reps?.let(::fmt)
    val weight = log.weight?.let { w ->
        when (log.weightUnit) {
            LB_UNIT -> "${fmt(w)} lb"
            KG_UNIT -> "${fmt(w)} kg"
            else -> fmt(w)
        }
    }
    return when {
        reps != null && weight != null -> "$reps × $weight"
        reps != null -> "$reps ${repsLabel(log.repsUnit)}"
        weight != null -> "– × $weight"
        else -> "–"
    }
}
