package io.github.barkerd427.wgerwear.session

import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Task 7: the words for what waits to upload (home) and for the end screen. */
class UploadTextTest {
    @Test fun waitingCounts() {
        assertEquals("1 set waiting to upload", waitingLine(UploadBacklog(1, 1, 0, 0, null)))
        assertEquals("3 sets waiting to upload", waitingLine(UploadBacklog(3, 1, 40, 0, null)))
        assertEquals("Workout data waiting to upload", waitingLine(UploadBacklog(0, 1, 0, 0, null)))
        assertEquals("Workout data waiting to upload", waitingLine(UploadBacklog(0, 0, 12, 0, null)))
        assertNull(waitingLine(UploadBacklog.EMPTY))
    }

    @Test fun theProblemShowsOnlyWhileSomethingIsPending() {
        assertEquals(listOf("2 sets waiting to upload", "Can't reach the server"), uploadLines(UploadBacklog(2, 1, 0, 0, SyncProblem.UNREACHABLE)))
        assertEquals(emptyList<String>(), uploadLines(UploadBacklog(0, 0, 0, 0, SyncProblem.UNREACHABLE)))
        assertEquals(listOf("1 item not accepted by the server"), uploadLines(UploadBacklog(0, 0, 0, 1, null)))
        assertEquals(listOf("2 sets waiting to upload"), uploadLines(UploadBacklog(2, 1, 0, 0, null)))
    }

    @Test fun theProblemCanBeLeftOut() {
        assertEquals(
            listOf("2 sets waiting to upload", "1 item not accepted by the server"),
            uploadLines(UploadBacklog(2, 1, 0, 1, SyncProblem.UNREACHABLE), showProblem = false),
        )
    }

    @Test fun refusedCopy() {
        assertNull(refusedLine(0))
        assertEquals("1 item not accepted by the server", refusedLine(1))
        assertEquals("7 items not accepted by the server", refusedLine(7))
    }

    @Test fun onlyTheServersTroubleIsToldOnTheEndScreen() {
        assertEquals("The server had a problem", endScreenProblem(SyncProblem.SERVER_ERROR))
        assertEquals("Server not answering properly", endScreenProblem(SyncProblem.BAD_ANSWER))
        assertNull(endScreenProblem(SyncProblem.UNREACHABLE))
        assertNull(endScreenProblem(null))
    }

    @Test fun theEndScreenSaysSyncingWhilePending() {
        val holding = FinishState(holding = true, rejectedAtFinish = 0, hrRefusedAtFinish = 0)
        val after = holding.copy(holding = false)
        assertEquals(listOf("Syncing…"), finishUploadLines(UploadBacklog(2, 1, 0, 0, null), holding))
        assertEquals(listOf("Syncing…"), finishUploadLines(UploadBacklog(2, 1, 0, 0, null), after))
        assertEquals(listOf("Syncing…"), finishUploadLines(UploadBacklog(2, 1, 0, 0, SyncProblem.UNREACHABLE), after))
        assertEquals(listOf("Syncing…", "The server had a problem"), finishUploadLines(UploadBacklog(2, 1, 0, 0, SyncProblem.SERVER_ERROR), after))
        assertEquals(listOf("Syncing…", "Server not answering properly"), finishUploadLines(UploadBacklog(0, 0, 4, 0, SyncProblem.BAD_ANSWER), holding))
        assertEquals(listOf("Everything uploaded ✓"), finishUploadLines(UploadBacklog.EMPTY, after))
    }

    @Test fun theEndScreenNeverSaysOpenWger() {
        listOf(UploadBacklog(2, 1, 0, 0, null), UploadBacklog(0, 0, 3, 1, SyncProblem.UNREACHABLE), UploadBacklog.EMPTY).forEach { b ->
            listOf(true, false).forEach { h -> assertFalse(finishUploadLines(b, FinishState(h, 0, 0)).any { it.startsWith("Open wger") }) }
        }
    }

    @Test fun theEndScreenCountsOnlyRefusalsSinceFinishOnBothQueues() {
        val f = FinishState(holding = false, rejectedAtFinish = 3, hrRefusedAtFinish = 5)
        assertEquals(listOf("Everything uploaded ✓"), finishUploadLines(UploadBacklog(0, 0, 0, 3, null, hrRefused = 5), f))
        assertEquals(listOf("1 item not accepted by the server"), finishUploadLines(UploadBacklog(0, 0, 0, 4, null, hrRefused = 5), f))
        assertEquals(listOf("1 item not accepted by the server"), finishUploadLines(UploadBacklog(0, 0, 0, 3, null, hrRefused = 6), f))
        assertEquals(listOf("Syncing…", "2 items not accepted by the server"), finishUploadLines(UploadBacklog(1, 1, 0, 4, null, hrRefused = 6), f))
    }

    @Test fun aRefusalDuringTheHoldShowsOnTheEndScreen() {
        assertEquals(listOf("1 item not accepted by the server"), finishUploadLines(UploadBacklog(0, 0, 0, 1, null, hrRefused = 1), FinishState(false, 1, 0)))
    }

    @Test fun withoutAFinishStateNothingCountsAsNew() {
        assertEquals(listOf("Everything uploaded ✓"), finishUploadLines(UploadBacklog(0, 0, 0, 9, null, hrRefused = 4), null))
    }

    @Test fun noTickWhileTheFinishTimeHeartRateIsNotRecorded() {
        // Nothing pending at Finish, the last heart-rate bucket is not queued yet: not "Everything uploaded".
        val atFinish = finishStateAt(holding = true, baseline = UploadBacklog.EMPTY, useHr = true, serial = 1)
        assertEquals(false, atFinish.hrRecorded)
        assertEquals(listOf("Syncing…"), finishUploadLines(UploadBacklog.EMPTY, atFinish))
        assertEquals(listOf("Syncing…"), finishUploadLines(UploadBacklog.EMPTY, atFinish.copy(holding = false)))
    }

    @Test fun theTickShowsOnceTheHeartRateIsRecordedAndNothingIsPending() {
        val recorded = finishStateAt(holding = false, baseline = UploadBacklog.EMPTY, useHr = true, serial = 1).copy(hrRecorded = true)
        assertEquals(listOf("Everything uploaded ✓"), finishUploadLines(UploadBacklog.EMPTY, recorded))
        assertEquals(listOf("Syncing…"), finishUploadLines(UploadBacklog(0, 0, 3, 0, null), recorded))
    }

    @Test fun withoutHeartRateTheTickShowsAtOnce() {
        val off = finishStateAt(holding = true, baseline = UploadBacklog(0, 0, 0, 2, null, hrRefused = 1), useHr = false, serial = 1)
        assertEquals(true, off.hrRecorded)
        assertEquals(2L, off.rejectedAtFinish)
        assertEquals(1L, off.hrRefusedAtFinish)
        assertEquals(listOf("Everything uploaded ✓"), finishUploadLines(UploadBacklog.EMPTY, off))
    }

    @Test fun theRefusalLineStillShowsWhileTheHeartRateIsNotRecorded() {
        val atFinish = finishStateAt(holding = true, baseline = UploadBacklog.EMPTY, useHr = true, serial = 1)
        assertEquals(listOf("Syncing…", "1 item not accepted by the server"), finishUploadLines(UploadBacklog(0, 0, 0, 1, null), atFinish))
    }
}
