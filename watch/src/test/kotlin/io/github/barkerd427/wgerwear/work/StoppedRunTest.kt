package io.github.barkerd427.wgerwear.work

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.barkerd427.wgerwear.core.sync.StopRestore
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.SyncQueue
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** What a run does with the problem record when WorkManager stops it, and a worker with no App behind it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StoppedRunTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var wm: WorkManager
    private val original = SyncWorker.depsOf

    private val s = mapOf<SyncQueue, String?>(SyncQueue.CRUD to "SERVER_ERROR", SyncQueue.HR to null)

    private class Fake(private val s: Map<SyncQueue, String?>) : StopRestore {
        val snapshots = AtomicInteger()
        val restores = Collections.synchronizedList(mutableListOf<Pair<Map<SyncQueue, String?>, SyncProblem>>())
        val restored = CountDownLatch(1)
        override suspend fun snapshot(): Map<SyncQueue, String?> {
            snapshots.incrementAndGet()
            return s
        }
        override suspend fun restore(s: Map<SyncQueue, String?>, only: SyncProblem) {
            restores += s to only
            restored.countDown()
        }
    }

    @Before
    fun up() {
        wm = workManagerFor(ctx)
        clearWork(wm)
    }

    @After
    fun down() {
        clearWork(wm)
        SyncWorker.depsOf = original
    }

    private fun enqueue() {
        wm.enqueueUniqueWork(SyncWorker.ONCE, ExistingWorkPolicy.REPLACE, SyncWorker.onceRequest(Constraints.NONE))
    }

    private fun info() = onceWork(wm).single()

    @Test
    fun aStoppedRunRestoresTheProblemRecord() {
        val fake = Fake(s)
        val started = CompletableDeferred<Unit>()
        SyncWorker.depsOf = { RunDeps(fake) { started.complete(Unit); awaitCancellation() } }
        enqueue()
        awaitOnMain(5_000, "the run to start") { started.isCompleted }
        wm.cancelUniqueWork(SyncWorker.ONCE)
        awaitOnMain(5_000, "cancelled and restored") { info().state == WorkInfo.State.CANCELLED && fake.restored.count == 0L }
        assertEquals("restore called once, with the run-start record and UNREACHABLE", listOf(s to SyncProblem.UNREACHABLE), fake.restores.toList())
        assertEquals("snapshot once, before the run", 1, fake.snapshots.get())
        assertEquals(WorkInfo.STOP_REASON_CANCELLED_BY_APP, info().stopReason)
    }

    @Test
    fun aRunThatEndsNormallyNeverRestores() {
        val fake = Fake(s)
        val runs = AtomicInteger()
        SyncWorker.depsOf = { RunDeps(fake) { runs.incrementAndGet(); SyncWorker.Run(ok = false, next = RunNext.RETRY_LATER) } }
        enqueue()
        awaitOnMain(5_000, "one run, retried later") { runs.get() == 1 && info().let { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 } }
        assertTrue("never restored", fake.restores.isEmpty())
    }

    @Test
    fun aRunThatThrowsNeverRestores() {
        val fake = Fake(s)
        SyncWorker.depsOf = { RunDeps(fake) { throw IllegalStateException("boom") } }
        enqueue()
        awaitOnMain(5_000, "the job to fail") { info().state == WorkInfo.State.FAILED }
        assertTrue("never restored", fake.restores.isEmpty())
    }

    @Test
    fun aSnapshotThatThrowsRetries() {
        val runs = AtomicInteger()
        val failing = object : StopRestore {
            override suspend fun snapshot(): Map<SyncQueue, String?> = throw IOException("db busy")
            override suspend fun restore(s: Map<SyncQueue, String?>, only: SyncProblem) = Unit
        }
        SyncWorker.depsOf = { RunDeps(failing) { runs.incrementAndGet(); SyncWorker.Run(ok = true) } }
        enqueue()
        awaitOnMain(5_000, "retried, not failed") { info().let { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 } }
        assertEquals("the run never started", 0, runs.get())
    }

    @Test
    fun aWorkerOutsideTheAppFailsClosed() {
        val messages = Collections.synchronizedList(mutableListOf<String>())
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                messages += record.message.orEmpty()
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(SyncWorker::class.java.name)
        logger.addHandler(handler)
        try {
            SyncWorker.depsOf = original // the default: the context is a plain Application, not the wger App
            enqueue()
            awaitOnMain(5_000, "the job to fail") { info().state == WorkInfo.State.FAILED }
        } finally {
            logger.removeHandler(handler)
        }
        val androidLog = ShadowLog.getLogs().joinToString("\n") { "${it.msg} ${it.throwable?.javaClass?.simpleName}" }
        assertFalse("no ClassCastException: $messages", messages.any { "ClassCastException" in it } || "ClassCastException" in androidLog)
        assertTrue("logged by class name: $messages", messages.any { "IllegalStateException" in it })
    }
}
