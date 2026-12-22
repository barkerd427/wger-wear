package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.getLong
import io.github.barkerd427.wgerwear.core.hr.HrSink
import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** A row's `t` is its bucket's start and sensor time can lead the recording's start; see [BacklogReader.waiting]. */
const val RECORDING_SCOPE_SKEW_MS = 10_000L

/**
 * What waits to upload and why. [sets] and [otherRows] count distinct rows queued in `ps_crud` (an edited
 * set counts once), [hr] the pending heart-rate rows (0 while the sink is disabled), [rejected] the parked
 * uploads. [problem] is the last failure of the queue that has something waiting.
 */
data class UploadBacklog(
    val sets: Long,
    val otherRows: Long,
    val hr: Long,
    val rejected: Long,
    val problem: SyncProblem?,
    val hrRefused: Long = 0,
    val hrExpired: Long = 0,
) {
    val pending get() = sets + otherRows + hr > 0

    companion object {
        val EMPTY = UploadBacklog(0, 0, 0, 0, null)
    }
}

/** What one hold (a finished workout or a recording) waits for. */
sealed interface BacklogScope {
    /** The session's own queue entries with `crudAfter < id <= crudUpTo`, and its pending heart-rate rows. */
    data class Workout(val sessionId: String, val crudAfter: Long, val crudUpTo: Long = Long.MAX_VALUE) : BacklogScope

    /** Pending session-less heart-rate rows of [kind] from [fromMs] (less [RECORDING_SCOPE_SKEW_MS]). */
    data class Recording(val kind: String, val fromMs: Long) : BacklogScope
}

data class ScopeWaiting(val crud: Long, val hr: Long) {
    val total get() = crud + hr
}

class BacklogReader(
    private val db: PowerSyncDatabase,
    private val hr: HrSink,
    private val health: SyncHealth,
    private val rejected: RejectedUploads,
    private val clock: Clock,
) {
    private suspend fun count(sql: String, params: List<Any?> = emptyList()): Long = db.get(sql, params) { it.getLong(0) ?: 0L }

    private suspend fun kvLong(key: String): Long? = kvGet(db, key)?.trim()?.toLongOrNull()

    suspend fun read(): UploadBacklog {
        val sets = count("SELECT count(DISTINCT json_extract(data, '$.id')) FROM ps_crud WHERE json_extract(data, '$.type') = ?", listOf(SETS_TABLE))
        val other = count(
            "SELECT count(DISTINCT json_extract(data, '$.type') || '/' || json_extract(data, '$.id')) FROM ps_crud WHERE json_extract(data, '$.type') <> ?",
            listOf(SETS_TABLE),
        )
        val hrPending = if (hr.enabled) hr.pendingCount() else 0L
        val problem = when {
            sets + other > 0 -> health.current(SyncQueue.CRUD)
            hrPending > 0 -> health.current(SyncQueue.HR)
            else -> null
        }
        val expiredAt = kvLong(HrSink.KV_EXPIRED_AT)
        val expiredShown = expiredAt != null && clock.millis() - expiredAt < Duration.ofDays(HrSink.EXPIRED_SHOWN_DAYS.toLong()).toMillis()
        return UploadBacklog(
            sets = sets,
            otherRows = other,
            hr = hrPending,
            rejected = rejected.count(),
            problem = problem,
            hrRefused = kvLong(HrSink.KV_REFUSED) ?: 0L,
            hrExpired = if (expiredShown) kvLong(HrSink.KV_EXPIRED) ?: 0L else 0L,
        )
    }

    /**
     * The backlog, again on every change of the tables it reads and of the connection status, and every
     * [tickMs] while something is pending (an upload completing changes neither a table nor the status).
     */
    fun watch(tickMs: Long = 5_000): Flow<UploadBacklog> = channelFlow {
        var last = UploadBacklog.EMPTY
        suspend fun emit() {
            last = read()
            send(last)
        }
        val changes = db.watch(WATCHED_SQL) { it.getLong(0) ?: 0L }.map { }
        val status = db.currentStatus.asFlow().map { }
        launch { merge(changes, status).collect { emit() } }
        launch {
            while (true) {
                delay(tickMs)
                if (last.pending) emit()
            }
        }
    }.distinctUntilChanged()

    /** The highest queue id, or 0 when the queue is empty. */
    suspend fun crudMark(): Long = count("SELECT coalesce(max(id), 0) FROM ps_crud")

    /** Queue entries with an id up to [mark] that have not uploaded yet. */
    suspend fun crudLeftUpTo(mark: Long): Long = count("SELECT count(*) FROM ps_crud WHERE id <= ?", listOf(mark))

    /**
     * What [scope] still waits for. An id cut-off is safe because `ps_crud.id` is AUTOINCREMENT (never
     * reused). A recording's first rows can lie just before `fromMs` (a row's `t` is its bucket's start,
     * Health Services stamps sensor time), hence [RECORDING_SCOPE_SKEW_MS]; that can only count rows of a
     * recording that ended less than that earlier, which lengthens a hold without passing its bound.
     */
    suspend fun waiting(scope: BacklogScope): ScopeWaiting = when (scope) {
        is BacklogScope.Workout -> ScopeWaiting(
            crud = count(
                "SELECT count(DISTINCT json_extract(data, '$.type') || '/' || json_extract(data, '$.id')) FROM ps_crud WHERE id > ? AND id <= ?",
                listOf(scope.crudAfter, scope.crudUpTo),
            ),
            hr = if (hr.enabled) count("SELECT count(*) FROM hr_buffer WHERE status = 'pending' AND session_id = ?", listOf(scope.sessionId)) else 0L,
        )
        is BacklogScope.Recording -> ScopeWaiting(
            crud = 0,
            hr = if (hr.enabled) {
                count(
                    "SELECT count(*) FROM hr_buffer WHERE status = 'pending' AND session_id IS NULL AND kind = ? AND t >= ?",
                    listOf(scope.kind, scope.fromMs - RECORDING_SCOPE_SKEW_MS),
                )
            } else {
                0L
            },
        )
    }

    private companion object {
        const val SETS_TABLE = "manager_workoutlog"

        /** One value that depends on every table the backlog reads, so `watch` re-runs on a change to any. */
        val WATCHED_SQL = listOf("manager_workoutlog", "manager_workoutsession", "hr_buffer", "upload_rejected", "kv")
            .joinToString(" + ") { "(SELECT count(*) FROM $it)" }
            .let { "SELECT $it" }
    }
}
