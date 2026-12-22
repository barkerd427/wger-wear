package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** An upload the server refused with a 200 `{error}`. [sent] is exactly the request body, [error] the `error` member's JSON text. */
data class CrudRejection(
    val key: String,
    val table: String,
    val id: String,
    val op: String,
    val sent: String,
    val error: String,
    val status: Int,
)

/** The longest refusal text kept; wger's answers are far shorter. */
private const val MAX_ERROR_CHARS = 500

/** Days a parked upload stays on the watch. */
const val REJECTED_KEEP_DAYS = 30

/**
 * Uploads the server refused, copied here before their CRUD transaction completes (a PowerSync transaction
 * that is never completed blocks every later one). Local only (`upload_rejected`, never uploaded); one row
 * per [CrudRejection.key], so a retry after a failed completion parks nothing twice.
 */
class RejectedUploads(private val db: PowerSyncDatabase, private val clock: Clock) {
    /** Stores [r], or refreshes its error, status and time when its key is already parked. One transaction. */
    suspend fun park(r: CrudRejection) {
        // Never end on half of a surrogate pair: the stored text must stay valid UTF-16.
        val error = r.error.take(MAX_ERROR_CHARS).let { if (it.length == MAX_ERROR_CHARS && it.last().isHighSurrogate()) it.dropLast(1) else it }
        val at = now()
        db.writeTransactionAsync { tx ->
            // Local-only views reject INSERT OR REPLACE: update when found, else insert (the kvSet pattern).
            if (tx.getOptionalAsync("SELECT 1 FROM upload_rejected WHERE id = ?", listOf(r.key)) { 1 } != null) {
                tx.executeAsync("UPDATE upload_rejected SET error = ?, status = ?, at = ? WHERE id = ?", listOf(error, r.status, at, r.key))
            } else {
                tx.executeAsync(
                    "INSERT INTO upload_rejected (id, table_name, row_id, op, sent, error, status, at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    listOf(r.key, r.table, r.id, r.op, r.sent, error, r.status, at),
                )
            }
        }
    }

    suspend fun count(): Long = db.get("SELECT count(*) FROM upload_rejected") { it.getLong(0) ?: 0L }

    fun watchCount(): Flow<Long> =
        db.watch("SELECT count(*) FROM upload_rejected") { it.getLong(0) ?: 0L }.map { it.firstOrNull() ?: 0L }

    /** Drops rows parked more than [keepDays] days ago and returns how many. */
    suspend fun purge(keepDays: Int = REJECTED_KEEP_DAYS): Int {
        val cutoff = now(clock.instant().minus(Duration.ofDays(keepDays.toLong())))
        return db.writeTransactionAsync { tx ->
            val n = tx.getAsync("SELECT count(*) FROM upload_rejected WHERE at < ?", listOf(cutoff)) { it.getLong(0) ?: 0L }
            if (n > 0) tx.executeAsync("DELETE FROM upload_rejected WHERE at < ?", listOf(cutoff))
            n.toInt()
        }
    }

    /** Whole-second ISO text, so the stored strings compare in time order. */
    private fun now(at: java.time.Instant = clock.instant()): String = at.truncatedTo(ChronoUnit.SECONDS).toString()
}
