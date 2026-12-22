package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.getString
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.Parsed
import io.github.barkerd427.wgerwear.core.model.parseDateSequenceGym
import io.github.barkerd427.wgerwear.core.model.parseExerciseName
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException

/**
 * The routine structure, which PowerSync does not sync: `GET /api/v2/routine/{id}/date-sequence-gym/`
 * stored raw in `routine_cache`, plus exercise names from `GET /api/v2/exerciseinfo/{id}/` in
 * `exercise_names`. A failed refresh keeps the previous cache (the UI shows "may have changed" when it
 * is stale). Requests follow the 401 rule of [TokenGate].
 */
class RoutineCache(
    private val http: HttpClient,
    private val baseUrl: String,
    tokens: AccessTokens,
    private val db: PowerSyncDatabase,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val gate = TokenGate(tokens)

    private suspend fun fetch(path: String): String {
        val res = gate.send { token -> http.get("$baseUrl$path") { bearerAuth(token) } }
        if (!res.status.isSuccess()) throw IOException("GET $path: HTTP ${res.status.value}")
        return res.bodyAsText()
    }

    suspend fun refresh(routineId: Long): List<DayPlan> {
        val json = fetch("/api/v2/routine/$routineId/date-sequence-gym/")
        val days = parseDateSequenceGym(json, routineId).rows
        val known = db.getAll("SELECT id FROM exercise_names") { it.getString("id") }.toSet()
        val names = days.flatMap { d -> d.entries.map { it.exerciseId } }.distinct()
            .filter { it > 0 && it.toString() !in known }
            .associateWith { id -> fetchName(id) }
        val now = clock.instant()
        db.writeTransactionAsync { tx ->
            names.forEach { (id, name) ->
                if (name != null) tx.executeAsync("INSERT INTO exercise_names (id, name) VALUES (?, ?)", listOf(id.toString(), name))
            }
            tx.executeAsync("DELETE FROM routine_cache WHERE id = ?", listOf(routineId.toString()))
            tx.executeAsync(
                "INSERT INTO routine_cache (id, json, fetched_at) VALUES (?, ?, ?)",
                listOf(routineId.toString(), json, now.toString()),
            )
        }
        return days
    }

    /** Best effort: a missing or unreadable exercise never blocks caching the plan (retried next refresh). */
    private suspend fun fetchName(id: Long): String? = try {
        parseExerciseName(fetch("/api/v2/exerciseinfo/$id/"))
    } catch (e: SignInRequiredException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The last stored plan and when it was fetched, or null. */
    suspend fun cached(routineId: Long): Pair<List<DayPlan>, Instant>? =
        cachedPlan(routineId)?.let { (days, at) -> days.rows to at }

    /** Like [cached], keeping the parse result's skipped-row count (for `NoPlan.partlyUnreadable`). */
    suspend fun cachedPlan(routineId: Long): Pair<Parsed<DayPlan>, Instant>? =
        db.getOptional("SELECT json, fetched_at FROM routine_cache WHERE id = ?", listOf(routineId.toString())) {
            it.getString("json") to it.getString("fetched_at")
        }?.let { (json, at) -> parseDateSequenceGym(json, routineId) to Instant.parse(at) }

    suspend fun exerciseName(exerciseId: Long): String? =
        db.getOptional("SELECT name FROM exercise_names WHERE id = ?", listOf(exerciseId.toString())) { it.getString("name") }

    /** Drops cached plans fetched more than [keepDays] days ago. */
    suspend fun purge(keepDays: Int = 14) {
        val cutoff = clock.instant().minus(Duration.ofDays(keepDays.toLong()))
        val stale = db.getAll("SELECT id, fetched_at FROM routine_cache") { it.getString("id") to it.getString("fetched_at") }
            .filter { (_, at) -> Instant.parse(at).isBefore(cutoff) }
            .map { it.first }
        stale.forEach { db.execute("DELETE FROM routine_cache WHERE id = ?", listOf(it)) }
    }
}
