package io.github.barkerd427.wgerwear.work

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import io.github.barkerd427.wgerwear.core.model.STALE_AFTER
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure rules of background sync: when a run asks to be retried, and which kicks may undo a backoff. */
class SyncPolicyTest {
    @Test
    fun appOpenKicksForPendingRowsOrAStalePlanOutsideAWorkout() {
        val hour = STALE_AFTER.toMillis()
        assertEquals(KickFrom.APP_OPEN, appOpenKick(pending = true, planStale = false, workoutOpen = true, signedIn = true, sinceLastStaleKickMs = 0))
        assertEquals(KickFrom.PLAN_STALE, appOpenKick(false, true, false, true, null))
        assertEquals(KickFrom.PLAN_STALE, appOpenKick(false, true, false, true, hour))
        assertNull(appOpenKick(false, true, false, true, hour - 1)) // throttled
        assertNull(appOpenKick(false, true, workoutOpen = true, signedIn = true, sinceLastStaleKickMs = null))
        assertNull(appOpenKick(false, true, false, signedIn = false, sinceLastStaleKickMs = null))
        assertNull(appOpenKick(false, false, false, true, null))
    }

    @Test
    fun aStalePlanKickKeepsAWaitingJob() =
        assertEquals(ExistingWorkPolicy.KEEP, kickPolicy(WorkInfo.State.ENQUEUED, KickFrom.PLAN_STALE))

    @Test
    fun aRunThatLeavesRowsRetriesLater() {
        val left = UploadBacklog(sets = 2, otherRows = 1, hr = 0, rejected = 0, problem = SyncProblem.UNREACHABLE)
        assertEquals(RunNext.RETRY_LATER, afterRun(tokensReadable = true, signedIn = true, after = left))
    }

    @Test
    fun nothingPendingOrSignedOutIsDone() {
        assertEquals(RunNext.DONE, afterRun(true, true, UploadBacklog.EMPTY))
        assertEquals(RunNext.DONE, afterRun(true, false, UploadBacklog(1, 0, 0, 0, null)))
        assertEquals("parked rows are not pending", RunNext.DONE, afterRun(true, true, UploadBacklog(0, 0, 0, 3, null)))
    }

    @Test
    fun aBusyTokenStoreRetries() {
        assertEquals(RunNext.RETRY_LATER, afterRun(tokensReadable = false, signedIn = false, after = UploadBacklog.EMPTY))
    }

    @Test
    fun aKickNeverCancelsARunningJob() {
        KickFrom.entries.forEach { assertEquals("$it", ExistingWorkPolicy.KEEP, kickPolicy(WorkInfo.State.RUNNING, it)) }
        listOf(null, WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED, WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED, WorkInfo.State.CANCELLED)
            .forEach { s ->
                listOf(KickFrom.USER, KickFrom.APP_OPEN, KickFrom.END_SCREEN, KickFrom.HOLD_END)
                    .forEach { assertEquals("$s $it", ExistingWorkPolicy.REPLACE, kickPolicy(s, it)) }
            }
    }

    @Test
    fun tileAndAppStartKicksKeepAWaitingJob() {
        listOf(
            null, WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED, WorkInfo.State.SUCCEEDED,
            WorkInfo.State.FAILED, WorkInfo.State.CANCELLED, WorkInfo.State.RUNNING,
        ).forEach { s ->
            listOf(KickFrom.TILE, KickFrom.APP_START).forEach { assertEquals("$s $it", ExistingWorkPolicy.KEEP, kickPolicy(s, it)) }
        }
    }

    @Test
    fun nothingPendingNeverKicks() = runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<KickFrom>())
        val rec = SyncKicker { from -> seen += from }
        assertFalse(SyncWorker.kickIfPending(UploadBacklog.EMPTY, rec, KickFrom.APP_START))
        assertEquals("nothing kicked", emptyList<KickFrom>(), seen.toList())
        assertTrue("something pending does", SyncWorker.kickIfPending(UploadBacklog(1, 0, 0, 0, null), rec, KickFrom.APP_START))
        assertEquals(listOf(KickFrom.APP_START), seen.toList())
    }
}
