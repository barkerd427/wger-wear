package io.github.barkerd427.wgerwear.work

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-17 / review R2: the follow-up run is decided from the pending count before and after the upload,
 * so a run cut off by the 60 s budget (the upload returns no count) still queues one; a run that made
 * no progress (server down, refusing, signed out) never does, so nothing loops.
 */
class HrBacklogTest {
    @Test
    fun aRunCutOffByTheBudgetStillFollowsUp() {
        // 900 pending, the budget ended after 120 were sent: the upload's own count was lost.
        assertTrue(SyncWorker.hrFollowUp(before = 900, after = 780))
    }

    @Test
    fun aFullShareWithRowsLeftFollowsUp() {
        assertTrue(SyncWorker.hrFollowUp(before = 700, after = 400))
    }

    @Test
    fun noProgressOrNothingLeftNeverFollowsUp() {
        assertFalse("server down: nothing sent", SyncWorker.hrFollowUp(before = 500, after = 500))
        assertFalse("all sent", SyncWorker.hrFollowUp(before = 50, after = 0))
        assertFalse("nothing pending", SyncWorker.hrFollowUp(before = 0, after = 0))
        assertFalse("new rows buffered during the run, none sent", SyncWorker.hrFollowUp(before = 10, after = 14))
    }
}
