package io.github.barkerd427.wgerwear.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class KindsTest {
    @Test fun weightStepByUnit() {
        assertEquals(2.5, weightStep(1), 0.0)
        assertEquals(2.5, weightStep(null), 0.0)
        assertEquals(5.0, weightStep(2), 0.0)
    }

    @Test fun kindForMapsCardioNamesAndMobility() {
        fun k(name: String) = kindFor(day("Cardio", entry(repsUnit = 4)), mapOf(1L to name))
        assertEquals(ExerciseKind.WALK, k("Walking"))
        assertEquals(ExerciseKind.RUN, k("Run - Interval Training"))
        assertEquals(ExerciseKind.TREADMILL, k("Treadmill Cardio"))
        assertEquals(ExerciseKind.ELLIPTICAL, k("Elliptical"))
        assertEquals(ExerciseKind.OTHER_CARDIO, k("Rowing Machine"))
        assertEquals(ExerciseKind.OTHER_CARDIO, k("Unknown"))
        assertEquals(ExerciseKind.STRENGTH, kindFor(day("Push A", entry()), mapOf(1L to "Run")))
        assertEquals(ExerciseKind.MOBILITY, kindFor(day("mobility flow", entry()), emptyMap()))
        assertEquals(ExerciseKind.STRENGTH, kindFor(day("Rest", rest = true), emptyMap()))
    }

    @Test fun kindForUsesWholeWordsOnly() {
        fun k(name: String) = kindFor(day("Cardio", entry(repsUnit = 4)), mapOf(1L to name))
        assertEquals(ExerciseKind.OTHER_CARDIO, k("Trunk rotation"))
        assertEquals(ExerciseKind.RUN, k("Treadmill run"))
        assertEquals(ExerciseKind.RUN, k("Running"))
        assertEquals(ExerciseKind.RUN, k("RUN"))
        assertEquals(ExerciseKind.TREADMILL, k("TREADMILL incline"))
        assertEquals(ExerciseKind.OTHER_CARDIO, k("Walkout"))
    }

    @Test fun kindForMobilityLabelWinsOverMinutesEntry() {
        val names = mapOf(1L to "Walk")
        assertEquals(ExerciseKind.MOBILITY, kindFor(day("Mobility 20", entry(repsUnit = 4)), names))
        assertEquals(ExerciseKind.WALK, kindFor(day("Zone 2", entry(repsUnit = 4)), names))
    }

    @Test fun kindForFixtureDays() {
        val days = parseDateSequenceGym(fixture("date-sequence-gym.json"), 2)
        val names = mapOf(73L to "Bench Press", 615L to "Squats", 1698L to "Barbell Row (Overhand)", 475L to "Pull-ups", 1104L to "Walking")
        assertEquals(ExerciseKind.STRENGTH, kindFor(days[0], names))
        assertEquals(ExerciseKind.WALK, kindFor(days[1], names))
        assertEquals(ExerciseKind.MOBILITY, kindFor(days[5], names))
    }
}
