package io.github.barkerd427.wgerwear.core.model

// The exercise kind rules and the weight step.

/** wger's weight unit id for kilograms. */
const val KG_UNIT = 1

/** wger's weight unit id for pounds. */
const val LB_UNIT = 2

/** Engineering choice (not from wger): plate-friendly increment, 2.5 kg or 5 lb. */
fun weightStep(weightUnit: Int?): Double = if (weightUnit == LB_UNIT) 5.0 else 2.5

enum class ExerciseKind { STRENGTH, WALK, RUN, TREADMILL, ELLIPTICAL, OTHER_CARDIO, MOBILITY }

private const val MINUTES_UNIT = 4

private val RUN_RE = Regex("""\b(run|runs|running)\b""", RegexOption.IGNORE_CASE)
private val TREADMILL_RE = Regex("""\btreadmill\b""", RegexOption.IGNORE_CASE)
private val ELLIPTICAL_RE = Regex("""\belliptical\b""", RegexOption.IGNORE_CASE)
private val WALK_RE = Regex("""\b(walk|walks|walking)\b""", RegexOption.IGNORE_CASE)

/**
 * Rules, checked in this order (F19). Task 12's Python `wger_session_type` must mirror them exactly.
 *  1. day label starts with "Mobility" (case-insensitive) -> MOBILITY.
 *  2. take the FIRST entry with repsUnit == 4 (minutes); none -> STRENGTH. Its exercise name is matched
 *     case-insensitively as whole words, first hit wins in this order:
 *       `\b(run|runs|running)\b` -> RUN, `\btreadmill\b` -> TREADMILL, `\belliptical\b` -> ELLIPTICAL,
 *       `\b(walk|walks|walking)\b` -> WALK, otherwise OTHER_CARDIO.
 *     ("Trunk rotation" is not RUN; "Treadmill run" is RUN because run is checked first.)
 *     Python: re.search(r"\b(run|runs|running)\b", name, re.I), and likewise for the others.
 */
fun kindFor(day: DayPlan, names: Map<Long, String>): ExerciseKind {
    if (day.label.startsWith("Mobility", ignoreCase = true)) return ExerciseKind.MOBILITY
    val minutes = day.entries.firstOrNull { it.target.repsUnit == MINUTES_UNIT } ?: return ExerciseKind.STRENGTH
    val n = names[minutes.exerciseId] ?: ""
    return when {
        RUN_RE.containsMatchIn(n) -> ExerciseKind.RUN
        TREADMILL_RE.containsMatchIn(n) -> ExerciseKind.TREADMILL
        ELLIPTICAL_RE.containsMatchIn(n) -> ExerciseKind.ELLIPTICAL
        WALK_RE.containsMatchIn(n) -> ExerciseKind.WALK
        else -> ExerciseKind.OTHER_CARDIO
    }
}
