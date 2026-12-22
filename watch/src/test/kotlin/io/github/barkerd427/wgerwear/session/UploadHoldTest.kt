package io.github.barkerd427.wgerwear.session

import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task 6: when the hold after Finish (or a recording's Stop) ends, and how its heart-rate retries are paced. */
class UploadHoldTest {
    @Test
    fun holdsWhileTheWorkoutHasRowsUpToFiveMinutes() {
        assertFalse(holdDone(32, true, heldMs = 60_000, epochChanged = false, signedIn = true))
        assertTrue(holdDone(32, true, heldMs = 300_000, epochChanged = false, signedIn = true))
    }

    @Test
    fun theBoundFollowsTheGivenHold() {
        val hold = Duration.ofSeconds(1)
        assertFalse(holdDone(5, true, heldMs = 999, epochChanged = false, signedIn = true, hold = hold))
        assertTrue(holdDone(5, true, heldMs = 1_000, epochChanged = false, signedIn = true, hold = hold))
        assertEquals(400L, hrAttemptLimitMs(600, hold))
        assertEquals(0L, hrAttemptLimitMs(2_000, hold))
    }

    @Test
    fun endsWhenDrainedButNotBeforeHeartRateIsRecorded() {
        assertFalse(holdDone(0, heartRateRecorded = false, heldMs = 1_000, epochChanged = false, signedIn = true))
        assertTrue(holdDone(0, heartRateRecorded = true, heldMs = 1_000, epochChanged = false, signedIn = true))
    }

    @Test
    fun aHoldEndsWhenTheAccountChanges() {
        assertTrue(holdDone(4, true, heldMs = 1_000, epochChanged = true, signedIn = true))
    }

    @Test
    fun aHoldEndsWhenSignInIsNeeded() {
        assertEquals(HoldEnd.SIGN_IN, holdEnd(4, true, 1_000, epochChanged = false, signedIn = false))
        assertEquals(HoldEnd.ACCOUNT, holdEnd(4, true, 1_000, epochChanged = true, signedIn = false))
    }

    @Test
    fun theEndReasonIsNamed() {
        assertEquals(HoldEnd.DRAINED, holdEnd(0, true, 1_000, epochChanged = false, signedIn = true))
        assertEquals(HoldEnd.DRAINED, holdEnd(0, true, 400_000, epochChanged = false, signedIn = true))
        assertEquals(HoldEnd.BOUND, holdEnd(3, true, 300_000, epochChanged = false, signedIn = true))
        assertNull(holdEnd(3, true, 1_000, epochChanged = false, signedIn = true))
    }

    @Test
    fun hrRetriesBackOffToAMinute() {
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L), (0..5).map(::hrRetryDelayMs))
    }

    @Test
    fun anHrAttemptNeverOutlivesTheHoldOrTwentySeconds() {
        assertEquals(20_000L, hrAttemptLimitMs(0))
        assertEquals(20_000L, hrAttemptLimitMs(280_000))
        assertEquals(1_000L, hrAttemptLimitMs(299_000))
        assertEquals(0L, hrAttemptLimitMs(400_000))
    }

    @Test
    fun hrTriesOnBackoffOrProgress() {
        assertTrue(hrProgress(3, crudNow = 2, lastUploaded = 0))
        assertTrue(hrProgress(3, 3, lastUploaded = 5))
        assertFalse(hrProgress(3, 3, 0))
        assertFalse(hrProgress(0, 0, 0))
        assertFalse(hrTryNow(sinceLastTryMs = 30_000, attempt = 4, progressed = false)) // backoff 60 s not yet over
        assertTrue(hrTryNow(sinceLastTryMs = 60_000, attempt = 4, progressed = false))
        assertTrue(hrTryNow(1_000, 4, progressed = true))
        assertFalse(hrTryNow(sinceLastTryMs = 1_000, attempt = 0, progressed = false)) // a recording whose attempts fail waits 5 s
        assertEquals(0, hrNextAttempt(attempt = 4, progressed = true))
        assertEquals(5, hrNextAttempt(4, progressed = false))
    }

    @Test
    fun aPollWithNoValueYetStillEnds() {
        assertEquals(HoldEnd.BOUND, holdEnd(null, true, 300_000, epochChanged = false, signedIn = true))
        assertEquals(HoldEnd.ACCOUNT, holdEnd(null, true, 1_000, epochChanged = true, signedIn = true))
        assertEquals(HoldEnd.SIGN_IN, holdEnd(null, true, 1_000, epochChanged = false, signedIn = false))
        assertNull("never DRAINED without a value", holdEnd(null, true, 1_000, epochChanged = false, signedIn = true))
    }

    @Test
    fun theEndStepsReleaseFirstAndKickOnlyWhenPending() {
        assertEquals(listOf(HoldEndStep.RELEASE_CONNECTION, HoldEndStep.KICK, HoldEndStep.STOP_SERVICE), holdEndSteps(pending = true))
        assertEquals(listOf(HoldEndStep.RELEASE_CONNECTION, HoldEndStep.STOP_SERVICE), holdEndSteps(pending = false))
    }

    @Test
    fun theHoldConstants() {
        assertEquals(Duration.ofMinutes(5), UPLOAD_HOLD)
        assertEquals(Duration.ofSeconds(30), HOLD_WAKE_MARGIN)
        assertEquals(Duration.ofSeconds(20), HR_IN_SESSION_LIMIT)
        assertEquals(Duration.ofSeconds(25), SET_UPLOAD_LOCK)
        assertEquals(20_000L, HR_ATTEMPT_CAP_MS)
        assertEquals("Syncing…", HOLD_TEXT)
    }
}
