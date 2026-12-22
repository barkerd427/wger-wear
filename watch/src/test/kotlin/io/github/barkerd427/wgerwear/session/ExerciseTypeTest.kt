package io.github.barkerd427.wgerwear.session

import androidx.health.services.client.data.ExerciseType
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import org.junit.Assert.assertEquals
import org.junit.Test

class ExerciseTypeTest {
    private val all = setOf(
        ExerciseType.WEIGHTLIFTING, ExerciseType.WALKING, ExerciseType.RUNNING, ExerciseType.RUNNING_TREADMILL,
        ExerciseType.ELLIPTICAL, ExerciseType.WORKOUT, ExerciseType.YOGA,
    )

    @Test
    fun kindsMapToTheirExerciseTypes() {
        assertEquals(ExerciseType.WEIGHTLIFTING, exerciseTypeFor(ExerciseKind.STRENGTH, all))
        assertEquals(ExerciseType.WALKING, exerciseTypeFor(ExerciseKind.WALK, all))
        assertEquals(ExerciseType.RUNNING, exerciseTypeFor(ExerciseKind.RUN, all))
        assertEquals(ExerciseType.RUNNING_TREADMILL, exerciseTypeFor(ExerciseKind.TREADMILL, all))
        assertEquals(ExerciseType.ELLIPTICAL, exerciseTypeFor(ExerciseKind.ELLIPTICAL, all))
        assertEquals(ExerciseType.WORKOUT, exerciseTypeFor(ExerciseKind.OTHER_CARDIO, all))
        assertEquals(ExerciseType.YOGA, exerciseTypeFor(ExerciseKind.MOBILITY, all))
    }

    @Test
    fun unsupportedTypesFallBackToWorkout() {
        val few = setOf(ExerciseType.WORKOUT, ExerciseType.WALKING)
        assertEquals(ExerciseType.WORKOUT, exerciseTypeFor(ExerciseKind.STRENGTH, few))
        assertEquals(ExerciseType.WORKOUT, exerciseTypeFor(ExerciseKind.MOBILITY, few))
        assertEquals(ExerciseType.WALKING, exerciseTypeFor(ExerciseKind.WALK, few))
    }
}
