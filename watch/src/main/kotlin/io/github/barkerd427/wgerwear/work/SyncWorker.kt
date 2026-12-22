package io.github.barkerd427.wgerwear.work

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.annotation.VisibleForTesting
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.sync.StopRestore
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.SyncQueue
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.core.sync.awaitCheckpointAfter
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Background sync (periodic every 2 h, plus one-shots after sign-in and from the tile):
 * connect -> this connection's first checkpoint -> `RoutineCache.refresh(current)` -> when the sink is enabled
 * `HrSink.ensureCategory()` and `HrSink.upload()` (the HR queue, F15) -> wait for the CRUD upload ->
 * disconnect -> tile update. Waiting for the first sync, the HR upload and the CRUD upload share one
 * 60 s budget. W-17 (C-M3): wger takes one HR row per request, so a run sends at most [HR_PER_RUN]
 * rows and stops at the budget; what is left stays pending for the next run, and a follow-up one-shot
 * run is queued while rows remain and the run made progress ([hrFollowUp]).
 *
 * Background is best effort (Doze starts nothing). A run that leaves anything pending while signed in
 * returns `Result.retry()` ([afterRun]); kicks ([kick]) start an upload whenever something becomes
 * pending and whenever the app comes forward. See [kickPolicy] for which kicks undo a backoff.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val deps = depsOf(applicationContext)
        val snapshot = try {
            deps.records.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("sync snapshot failed: ${e.javaClass.simpleName}")
            return Result.retry()
        }
        val run = try {
            try {
                deps.run()
            } finally {
                if (isStopped) restoreAfterStop(deps.records, snapshot)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("sync run failed: ${e.javaClass.simpleName}")
            return Result.failure()
        }
        if (run.hrBacklog) {
            followUp(applicationContext)
            return Result.success()
        }
        return if (run.next == RunNext.RETRY_LATER) Result.retry() else Result.success()
    }

    /**
     * A stopped run is not a server problem: an `UNREACHABLE` it wrote while WorkManager was cutting it off goes
     * back to the run-start record (rows stay queued either way). Under [NonCancellable]: the run is cancelled.
     */
    private suspend fun restoreAfterStop(records: StopRestore, snapshot: Map<SyncQueue, String?>) {
        withContext(NonCancellable) {
            try {
                records.restore(snapshot, SyncProblem.UNREACHABLE)
            } catch (e: Exception) {
                log.info("could not restore the sync problem records: ${e.javaClass.simpleName}")
            }
            // The stop reason exists from API 31; the app's minimum is 30.
            val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason else WorkInfo.STOP_REASON_UNKNOWN
            log.info("sync run stopped, reason $reason")
        }
    }

    /** One run's outcome. [hrBacklog]: rows are still pending after a run that sent some ([hrFollowUp]). */
    data class Run(val ok: Boolean, val hrBacklog: Boolean = false, val next: RunNext = RunNext.DONE)

    companion object {
        private const val PERIODIC = "wger-sync-periodic"
        internal const val ONCE = "wger-sync-once"
        private const val FOLLOW_UP = "wger-sync-hr-follow-up"
        private val BUDGET: Duration = Duration.ofSeconds(60)
        private val BACKOFF: Duration = Duration.ofSeconds(30)

        /** W-17: HR rows per background run (one request each); an alias of [HrSink.HR_PER_RUN]. */
        const val HR_PER_RUN = HrSink.HR_PER_RUN
        private val log: Logger = Logger.getLogger(SyncWorker::class.java.name)

        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /**
         * The worker's two collaborators, behind a seam so Robolectric tests need no `App`, `Graph` or database.
         * Outside the wger `App` the run fails closed: the job ends `FAILED`, never with a `ClassCastException`.
         */
        @VisibleForTesting
        @Volatile
        internal var depsOf: (Context) -> RunDeps = { ctx ->
            (ctx.applicationContext as? App)?.graph?.let { g -> RunDeps(g.syncHealth) { syncRun(g) } }
                ?: RunDeps(NoRestore) { throw IllegalStateException("not the wger App") }
        }

        /** Every one-shot: a regular job (never expedited), exponential 30 s backoff, tagged [ONCE]. */
        fun onceRequest(constraints: Constraints = network, initialDelay: Duration = Duration.ZERO): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF)
                .addTag(ONCE)
                .apply { if (!initialDelay.isZero) setInitialDelay(initialDelay) }
                .build()

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(2, TimeUnit.HOURS)
                    .setConstraints(network)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF)
                    .build(),
            )
        }

        /**
         * Asks for an upload now: reads the one-shot's state, then enqueues it under [kickPolicy]. The read and
         * the enqueue are not atomic, and that race is accepted: a job that starts in between is replaced by a
         * `REPLACE` kick, the stopped run puts back its `UNREACHABLE` record, the replacement starts at once and
         * a resent op is harmless (the view acks an existing PUT, a missing PATCH or DELETE and a duplicate
         * heart-rate `external_id`). The cost is one partial run.
         */
        suspend fun kick(context: Context, from: KickFrom) {
            log.info("kick ${from.name}")
            val wm = WorkManager.getInstance(context)
            val infos = wm.getWorkInfosForUniqueWork(ONCE).await()
            val state = (infos.firstOrNull { it.state == WorkInfo.State.RUNNING } ?: infos.firstOrNull { !it.state.isFinished })?.state
            wm.enqueueUniqueWork(ONCE, kickPolicy(state, from), onceRequest()).result.await()
        }

        /** Kicks [from] when [backlog] has something pending; true when it did. */
        suspend fun kickIfPending(backlog: UploadBacklog, kicker: SyncKicker, from: KickFrom): Boolean {
            if (!backlog.pending) return false
            kicker.kick(from)
            return true
        }

        /**
         * W-17 / review R2: whether rows remain after a run that made progress. Decided from the pending
         * counts, not the upload's return value, which a run cut off by the budget never delivers. A run
         * that sent nothing (server down, refusing, paused) never follows up, so nothing loops.
         */
        fun hrFollowUp(before: Long, after: Long): Boolean = after > 0 && after < before

        /**
         * W-17: one more run after this one (appended, so it never replaces a running one), queued only
         * when a run made full progress and rows remain; a server that refuses or is down never loops.
         */
        fun followUp(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                FOLLOW_UP,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                onceRequest(),
            )
        }

        /**
         * One sync run. Never throws except for cancellation; a signed-out or paused app does nothing.
         * Returns false when the token store cannot be read yet (Keystore busy): WorkManager retries.
         */
        suspend fun syncOnce(g: Graph): Boolean = syncRun(g).ok

        suspend fun syncRun(g: Graph): Run = g.syncLock.withLock { syncLocked(g) }

        private suspend fun syncLocked(g: Graph): Run {
            try {
                g.tokenManager.load()
            } catch (e: IOException) {
                log.info("token store busy; sync skipped")
                return Run(ok = false, next = RunNext.RETRY_LATER)
            }
            if (!g.signedIn) return Run(ok = true)
            var hrBefore = 0L
            val deadline = System.nanoTime() + BUDGET.toNanos()
            fun remainingMs() = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
            try {
                // The checkpoint wait applies only to a connection this run opens (connectAndCatchUp). `before`
                // is read first because that wait compares against it; a held connection waits for nothing.
                val before = g.db.currentStatus.lastSyncedAt
                // A running session already holds the connection (it connected at its start): no second one.
                val caughtUp = connectAndCatchUp(
                    holdsConnection = g.sessions.holdsConnection,
                    connect = { g.connectSync() },
                    awaitCheckpoint = { g.db.awaitCheckpointAfter(before) },
                    timeoutMs = remainingMs(),
                )
                if (!caughtUp) {
                    log.info("no checkpoint within the sync budget; the cached plan may be stale")
                }
                step("routine refresh") { g.todayReader.currentRoutineId()?.let { g.routineCache.refresh(it) } }
                if (g.hrSink.enabled) {
                    step("hr category") { g.hrSink.ensureCategory() }
                    // Bounded by count and by the run's budget; a cut-off request is resent next time
                    // (same id and external_id: acknowledged as already stored).
                    hrBefore = g.hrSink.pendingCount()
                    withTimeoutOrNull(remainingMs()) { g.hrSink.upload(maxRows = HR_PER_RUN) }
                }
                withTimeoutOrNull(remainingMs()) {
                    while (true) {
                        val s = g.db.currentStatus
                        if (g.db.getCrudBatch() == null && !s.uploading && !s.downloading) break
                        delay(500)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.info("sync run ended early: ${e.javaClass.simpleName}")
            } finally {
                // A running session keeps its connection (the controller ends it once its queue has drained).
                if (!g.sessions.holdsConnection) runCatching { g.db.disconnect() }
                g.tokenManager.awaitPersisted()
                g.requestTileUpdate()
            }
            step("purge") {
                g.hrSink.purge()
                g.rejectedUploads.purge()
                g.routineCache.purge()
            }
            var next = if (g.signedIn) RunNext.RETRY_LATER else RunNext.DONE // unreadable backlog: try again
            step("backlog") { next = afterRun(tokensReadable = true, signedIn = g.signedIn, after = g.backlog.read()) }
            var backlog = false
            step("hr backlog") {
                val left = if (g.hrSink.enabled) g.hrSink.pendingCount() else 0L
                if (left > 0) log.info("hr backlog: $left row(s) pending after this run (from $hrBefore)")
                backlog = hrFollowUp(hrBefore, left)
            }
            return Run(ok = true, hrBacklog = backlog, next = next)
        }

        private suspend fun step(what: String, block: suspend () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.info("$what failed: ${e.javaClass.simpleName}")
            }
        }
    }
}

/**
 * Opens the run's connection and waits for it to catch up. A session's held connection is already live and
 * caught up, so the run reuses it and does not wait: no checkpoint is due, and waiting would hold the sync
 * lock for the whole budget while the session's heart-rate upload needs it. Only a connection this run opens
 * waits for its checkpoint, bounded by [timeoutMs]. Returns false when that wait timed out.
 */
internal suspend fun connectAndCatchUp(
    holdsConnection: Boolean,
    connect: suspend () -> Unit,
    awaitCheckpoint: suspend () -> Unit,
    timeoutMs: Long,
): Boolean {
    if (holdsConnection) return true
    connect()
    return withTimeoutOrNull(timeoutMs) { awaitCheckpoint() } != null
}

/** What WorkManager does after a run. */
enum class RunNext { DONE, RETRY_LATER }

/**
 * [RunNext.RETRY_LATER] exactly when the token store could not be read, or the app is signed in and still has
 * something pending ([UploadBacklog.pending]: parked rows are not).
 */
fun afterRun(tokensReadable: Boolean, signedIn: Boolean, after: UploadBacklog): RunNext =
    if (!tokensReadable || (signedIn && after.pending)) RunNext.RETRY_LATER else RunNext.DONE

/** The worker's problem records and its run, as [SyncWorker.depsOf] hands them over. */
class RunDeps(val records: StopRestore, val run: suspend () -> SyncWorker.Run)

/** For a worker that has no wger `App` behind it: nothing to snapshot or restore. */
internal object NoRestore : StopRestore {
    override suspend fun snapshot(): Map<SyncQueue, String?> = emptyMap()

    override suspend fun restore(snapshot: Map<SyncQueue, String?>, only: SyncProblem) = Unit
}
