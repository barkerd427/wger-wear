package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.getLongOptional
import com.powersync.db.getStringOptional
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.Parsed
import io.github.barkerd427.wgerwear.core.model.RoutineRow
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.core.model.currentRoutine
import io.github.barkerd427.wgerwear.core.model.resolveToday
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * What the home screen and the tile show for today: the resolved [today], whether it is [done] (a
 * session for today's `day_id`, dated today, whose logs leave no current step) and the first
 * exercise's cached name.
 */
data class TodayView(val today: Today, val done: Boolean, val firstExercise: String?)

/**
 * Reads [TodayView] from the synced `manager_routine` / session / log tables and the local
 * `routine_cache`. Malformed routine rows and cached plan days are counted and surface as
 * `NoPlan(partlyUnreadable = true)`, never as a rest day.
 */
class TodayReader(
    private val db: PowerSyncDatabase,
    private val cache: RoutineCache,
    private val clock: Clock,
    private val zoneOf: () -> ZoneId,
) {
    /** A fixed zone (tests); the app passes `{ ZoneId.systemDefault() }` (M3). */
    constructor(db: PowerSyncDatabase, cache: RoutineCache, clock: Clock, zone: ZoneId) : this(db, cache, clock, { zone })

    private val zone: ZoneId get() = zoneOf()

    /** The synced routines; rows with unreadable dates are skipped and counted. */
    suspend fun routines(): Parsed<RoutineRow> {
        val rows = db.getAll("SELECT id, name, description, created, start, \"end\", is_template FROM manager_routine") { c ->
            runCatching<RoutineRow> {
                RoutineRow(
                    id = c.getStringOptional("id")!!.toLong(),
                    name = c.getStringOptional("name") ?: "",
                    description = c.getStringOptional("description") ?: "",
                    start = LocalDate.parse(c.getStringOptional("start")!!.take(10)),
                    end = LocalDate.parse(c.getStringOptional("end")!!.take(10)),
                    created = parseInstant(c.getStringOptional("created")!!)!!,
                    isTemplate = (c.getLongOptional("is_template") ?: 0L) != 0L,
                )
            }
        }
        val ok = rows.mapNotNull { it.getOrNull() }
        return Parsed<RoutineRow>(ok, rows.size - ok.size)
    }

    suspend fun currentRoutineId(): Long? = currentRoutine(routines(), clock.instant().atZone(zone).toLocalDate())?.id

    suspend fun read(): TodayView {
        val now = clock.instant()
        val today = now.atZone(zone).toLocalDate()
        val routines = routines()
        val current = currentRoutine(routines, today)
        val plan = current?.let { cache.cachedPlan(it.id) }
        val resolved = resolveToday(
            rows = routines,
            cached = if (current != null && plan != null) mapOf(current.id to plan.first.rows) else emptyMap(),
            today = today,
            cacheFetchedAt = plan?.second,
            now = now,
            skipped = routines.skipped + (plan?.first?.skipped ?: 0),
        )
        return when (resolved) {
            is Today.Workout -> TodayView(
                resolved,
                done = isDone(resolved.day, today),
                firstExercise = resolved.day.entries.firstOrNull()?.let { cache.exerciseName(it.exerciseId) },
            )
            else -> TodayView(resolved, done = false, firstExercise = null)
        }
    }

    /** Re-reads whenever a table it depends on changes. */
    fun watch(): Flow<TodayView> = db.onChange(TABLES, triggerImmediately = true).map { read() }

    private suspend fun isDone(day: DayPlan, today: LocalDate): Boolean {
        val dayId = day.dayId ?: return false
        val sessions = db.getAll(
            "SELECT id, datetime_start, date FROM manager_workoutsession " +
                "WHERE routine_id = ? AND day_id = ? AND coalesce(notes, '') NOT LIKE ?",
            listOf(day.routineId, dayId, "$STOP_NOTES_PREFIX%"),
        ) { c -> Triple(c.getStringOptional("id") ?: "", c.getStringOptional("datetime_start"), c.getStringOptional("date")) }
        val store = GymStore(db, clock, zoneOf)
        return sessions
            .filter { (_, start, date) ->
                start?.let(::parseInstant)?.atZone(zone)?.toLocalDate()?.let { it == today } ?: (date?.take(10) == today.toString())
            }
            .any { (id, _, _) -> currentStep(day, store.sessionLogs(id).first()) == null }
    }

    companion object {
        val TABLES = setOf("manager_routine", "manager_workoutsession", "manager_workoutlog", "routine_cache", "exercise_names")
    }
}
