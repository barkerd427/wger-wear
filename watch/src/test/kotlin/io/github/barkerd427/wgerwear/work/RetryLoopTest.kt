package io.github.barkerd427.wgerwear.work

import android.app.Application
import android.content.Context
import android.os.Looper.getMainLooper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.barkerd427.wgerwear.core.sync.StopRestore
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.SyncQueue
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The retry loop as WorkManager runs it: a run that leaves rows pending retries after its backoff, and only
 * the kicks that may undo that backoff do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RetryLoopTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var wm: WorkManager
    private val original = SyncWorker.depsOf
    private val runs = AtomicInteger()

    private object NoRecords : StopRestore {
        override suspend fun snapshot(): Map<SyncQueue, String?> = emptyMap()
        override suspend fun restore(s: Map<SyncQueue, String?>, only: SyncProblem) = Unit
    }

    @Before
    fun up() {
        networkUp(ctx)
        wm = workManagerFor(ctx)
        clearWork(wm)
        SyncWorker.depsOf = { RunDeps(NoRecords) { runs.incrementAndGet(); SyncWorker.Run(ok = false, next = RunNext.RETRY_LATER) } }
    }

    @After
    fun down() {
        clearWork(wm)
        SyncWorker.depsOf = original
    }

    /** [awaitOnMain] that also reports the network to WorkManager's constraint tracking on every check. */
    private fun await(what: String, condition: () -> Boolean) = awaitOnMain(5_000, what) {
        deliverNetwork(ctx)
        condition()
    }

    private fun live() = onceWork(wm).filter { !it.state.isFinished }

    /** Enqueues the job and waits for its first run, which leaves it ENQUEUED for a retry; returns its id. */
    private fun firstRunDone(): UUID {
        wm.enqueueUniqueWork(SyncWorker.ONCE, ExistingWorkPolicy.REPLACE, SyncWorker.onceRequest(Constraints.NONE))
        await("the first run, waiting out its backoff") {
            runs.get() == 1 && live().singleOrNull()?.let { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 } == true
        }
        return live().single().id
    }

    @Test
    fun aWorkerRequestedTileViewDoesNotUndoTheBackoff() {
        val id = firstRunDone()
        // The tile request that the run's own requestTileUpdate() brings back.
        runBlocking { SyncWorker.kick(ctx, KickFrom.TILE) }
        repeat(10) {
            shadowOf(getMainLooper()).idleFor(Duration.ofSeconds(1))
            Thread.sleep(1_000)
        }
        assertEquals("no second run", 1, runs.get())
        val now = live()
        assertEquals("one once work", 1, now.size)
        assertEquals("same id", id, now.single().id)
        assertEquals(WorkInfo.State.ENQUEUED, now.single().state)
        assertEquals(1, now.single().runAttemptCount)
    }

    @Test
    fun anAppOpenDuringTheBackoffRunsAtOnce() {
        val id = firstRunDone()
        runBlocking { SyncWorker.kick(ctx, KickFrom.APP_OPEN) }
        await("the second run") { runs.get() == 2 }
        assertEquals("the id changed", true, onceWork(wm).any { it.id != id })
    }
}
