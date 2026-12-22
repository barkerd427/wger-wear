package io.github.barkerd427.wgerwear.work

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import java.time.Duration
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a kick enqueues. These tests never idle the main looper while waiting, so an enqueued job
 * stays queued whatever the (fake) constraint tracking says; a parked run is the second guard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SchedulingTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var wm: WorkManager
    private val original = SyncWorker.depsOf

    @Before
    fun up() {
        SyncWorker.depsOf = { RunDeps(NoRestore) { awaitCancellation() } }
        wm = workManagerFor(ctx)
        clearWork(wm)
    }

    @After
    fun down() {
        clearWork(wm)
        SyncWorker.depsOf = original
    }

    private fun once() = onceWork(wm, idle = false)

    @Test
    fun aKickSchedulesARegularConnectedJob() = runBlocking {
        SyncWorker.kick(ctx, KickFrom.USER)
        val info = once().single()
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        val spec = specOf(ctx, info)
        assertFalse("not expedited", spec.expedited)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(30_000L, spec.backoffDelayDuration)
        assertTrue(WorkInfo.State.ENQUEUED == info.state)
    }

    @Test
    fun aKickReplacesAJobInBackoff() = runBlocking {
        wm.enqueueUniqueWork(SyncWorker.ONCE, androidx.work.ExistingWorkPolicy.REPLACE, SyncWorker.onceRequest(initialDelay = Duration.ofHours(1)))
        val before = once().single { !it.state.isFinished }
        assertEquals(Duration.ofHours(1).toMillis(), specOf(ctx, before).initialDelay)
        SyncWorker.kick(ctx, KickFrom.APP_OPEN)
        val live = once().filter { !it.state.isFinished }
        assertEquals("one once work", 1, live.size)
        assertNotEquals("a new id", before.id, live.single().id)
        assertEquals(0L, specOf(ctx, live.single()).initialDelay)
    }

    @Test
    fun aTileKickKeepsAJobInBackoff() = runBlocking {
        wm.enqueueUniqueWork(SyncWorker.ONCE, androidx.work.ExistingWorkPolicy.REPLACE, SyncWorker.onceRequest(initialDelay = Duration.ofHours(1)))
        val before = once().single { !it.state.isFinished }
        SyncWorker.kick(ctx, KickFrom.TILE)
        SyncWorker.kick(ctx, KickFrom.APP_START)
        val live = once().filter { !it.state.isFinished }
        assertEquals(1, live.size)
        assertEquals("same id", before.id, live.single().id)
        assertEquals(Duration.ofHours(1).toMillis(), specOf(ctx, live.single()).initialDelay)
    }

    @Test
    fun aTileKickStartsAnUploadWhenNoneIsScheduled() = runBlocking {
        SyncWorker.kick(ctx, KickFrom.TILE)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), once().map { it.state })

        // A cancelled job is finished: KEEP replaces it.
        wm.cancelUniqueWork(SyncWorker.ONCE).result.get()
        assertEquals(listOf(WorkInfo.State.CANCELLED), once().map { it.state })
        SyncWorker.kick(ctx, KickFrom.TILE)
        assertEquals(1, once().count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun somethingPendingKicks() = runBlocking {
        assertTrue(SyncWorker.kickIfPending(UploadBacklog(1, 1, 0, 0, null), WorkManagerKicker(ctx), KickFrom.APP_OPEN))
        assertEquals(listOf(WorkInfo.State.ENQUEUED), once().map { it.state })
    }

    @Test
    fun theRequestHelperTakesConstraintsAndADelay() {
        val r = SyncWorker.onceRequest(Constraints.NONE, Duration.ofSeconds(5))
        assertEquals(NetworkType.NOT_REQUIRED, r.workSpec.constraints.requiredNetworkType)
        assertEquals(5_000L, r.workSpec.initialDelay)
        assertTrue(SyncWorker.ONCE in r.tags)
    }
}
