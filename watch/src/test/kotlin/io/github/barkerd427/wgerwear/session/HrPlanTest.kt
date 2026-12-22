package io.github.barkerd427.wgerwear.session

import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.ExerciseTrackedStatus
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HrPlanTest {
    @Test
    fun anotherAppsExerciseIsNeverTakenOverWithoutAsking() {
        assertEquals(HrPlan.ASK, hrPlan(otherAppActive = true, permitted = true, choice = null))
        assertEquals(HrPlan.START, hrPlan(otherAppActive = true, permitted = true, choice = HrChoice.TAKE_OVER))
        assertEquals(HrPlan.NONE, hrPlan(otherAppActive = true, permitted = true, choice = HrChoice.WITHOUT_HR))
    }

    @Test
    fun noOtherExerciseStartsHr() {
        assertEquals(HrPlan.START, hrPlan(otherAppActive = false, permitted = true, choice = null))
        assertEquals(HrPlan.NONE, hrPlan(otherAppActive = false, permitted = true, choice = HrChoice.WITHOUT_HR))
    }

    @Test
    fun withoutPermissionThereIsNoHrAndNoQuestion() {
        assertEquals(HrPlan.NONE, hrPlan(otherAppActive = true, permitted = false, choice = null))
        assertEquals(HrPlan.NONE, hrPlan(otherAppActive = false, permitted = false, choice = HrChoice.TAKE_OVER))
    }

    @Test
    fun onlyOurOwnLeftoverExerciseIsEnded() {
        assertTrue(shouldEndLeftover(ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS, liveSession = false))
        assertFalse(shouldEndLeftover(ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS, liveSession = true))
        assertFalse(shouldEndLeftover(ExerciseTrackedStatus.OTHER_APP_IN_PROGRESS, liveSession = false))
        assertFalse(shouldEndLeftover(ExerciseTrackedStatus.NO_EXERCISE_IN_PROGRESS, liveSession = false))
    }

    @Test
    fun fgsNeedsAHealthPrerequisitePermission() {
        val none = { _: String -> false }
        val activity = { p: String -> p == "android.permission.ACTIVITY_RECOGNITION" }
        assertFalse(fgsPermitted(36, none))
        assertTrue(fgsPermitted(36, activity))
        assertTrue(fgsPermitted(36) { it == "android.permission.health.READ_HEART_RATE" })
        assertTrue(fgsPermitted(35) { it == "android.permission.BODY_SENSORS" })
        assertFalse(hrPermitted(36) { it == "android.permission.BODY_SENSORS" })
    }

    @Test
    fun mirroredStatusValuesMatchTheLibrary() {
        assertEquals(ExerciseTrackedStatus.OTHER_APP_IN_PROGRESS, TRACKED_OTHER_APP)
        assertEquals(ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS, TRACKED_OWNED)
    }

    /** R4: "Continue without heart rate" is re-checked: a freed exercise slot starts HR after all. */
    @Test
    fun withoutHrIsReconsideredWhenTheOtherExerciseEnded() {
        assertEquals(null, reconsiderChoice(HrChoice.WITHOUT_HR, otherAppActiveNow = false))
        assertEquals(HrPlan.START, hrPlan(false, true, reconsiderChoice(HrChoice.WITHOUT_HR, otherAppActiveNow = false)))
        assertEquals(HrChoice.WITHOUT_HR, reconsiderChoice(HrChoice.WITHOUT_HR, otherAppActiveNow = true))
        assertEquals(HrPlan.NONE, hrPlan(true, true, reconsiderChoice(HrChoice.WITHOUT_HR, otherAppActiveNow = true)))
        assertEquals(HrChoice.TAKE_OVER, reconsiderChoice(HrChoice.TAKE_OVER, otherAppActiveNow = false))
    }

    @Test
    fun availabilityIdsMatchTheLibrary() {
        assertEquals(DataTypeAvailability.UNKNOWN.id, AVAILABILITY_UNKNOWN)
        assertEquals(DataTypeAvailability.AVAILABLE.id, AVAILABILITY_AVAILABLE)
        assertEquals(DataTypeAvailability.ACQUIRING.id, AVAILABILITY_ACQUIRING)
        assertEquals(DataTypeAvailability.UNAVAILABLE.id, AVAILABILITY_UNAVAILABLE)
        assertEquals(DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY.id, AVAILABILITY_OFF_BODY)
        assertEquals(HrAvailability.UNKNOWN, hrAvailabilityOf(DataTypeAvailability.UNKNOWN.id))
        assertEquals(HrAvailability.AVAILABLE, hrAvailabilityOf(DataTypeAvailability.AVAILABLE.id))
        assertEquals(HrAvailability.ACQUIRING, hrAvailabilityOf(DataTypeAvailability.ACQUIRING.id))
        assertEquals(HrAvailability.UNAVAILABLE, hrAvailabilityOf(DataTypeAvailability.UNAVAILABLE.id))
        assertEquals(HrAvailability.OFF_BODY, hrAvailabilityOf(DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY.id))
    }

    @Test
    fun anUnrecognisedAvailabilityIdIsUnknown() {
        assertEquals(HrAvailability.UNKNOWN, hrAvailabilityOf(99))
        assertEquals(HrAvailability.UNKNOWN, hrAvailabilityOf(-1))
    }

    @Test
    fun onlyHeartRateAvailabilityChangesAreReported() {
        assertEquals(HrAvailability.OFF_BODY, hrAvailabilityFor(DataType.HEART_RATE_BPM, DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY))
        assertEquals(null, hrAvailabilityFor(DataType.CALORIES_TOTAL, DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY))
        assertEquals(null, hrAvailabilityFor(DataType.STEPS_DAILY, DataTypeAvailability.UNAVAILABLE))
    }
}
