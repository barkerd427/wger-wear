package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.SqlCursor
import com.powersync.db.getDoubleOptional
import com.powersync.db.getLongOptional
import com.powersync.db.getString
import com.powersync.db.getStringOptional
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.github.barkerd427.wgerwear.core.uuid.uuid7Tagged
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.logging.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** A correction to a logged row; null leaves the column as it is (no field can be set to empty). */
data class LogChange(val reps: Double? = null, val weight: Double? = null, val rir: Double? = null) {
    val isEmpty: Boolean get() = reps == null && weight == null && rir == null
}

/** What [GymStore.updateLog] did. */
enum class LogUpdate { MISSING, UNCHANGED, WRITTEN }

/** One `manager_workoutlog` row as the step engine and the UI need it. */
data class LogRow(
    val id: String,
    val slotEntryId: Long?,
    val exerciseId: Long,
    val reps: Double?,
    val weight: Double?,
    val rir: Double?,
    val at: Instant,
    val weightUnit: Int? = null,
    val repsUnit: Int? = null,
)

/** History reader: a stop session an older release wrote is never joined (and never closes a day). */
const val STOP_NOTES_PREFIX = "[coach-watch stop="

/**
 * Notes markers on a workout session the watch ended without a completed workout (fix wave W-1/W-2,
 * shared contract with family-assistant): the session never closes a day and never advances a program.
 */
const val ENDED_IDLE = "[coach-watch ended=idle]"

/** Flutter's `sessionMaxDuration`: how long after its start an open session still picks up logs. */
val SESSION_MAX_DURATION: Duration = Duration.ofHours(5)

/**
 * Clock skew allowed between the watch and the device that wrote a session (W-9, T13 N1): a start up
 * to this far ahead of the watch's now is still "started". Ends get no skew: an end is an end.
 */
val CLOCK_SKEW: Duration = Duration.ofMinutes(5)

/**
 * Sessions and logs on the watch, written through the PowerSync CRUD queue so they upload with
 * [WgerConnector] and sync with the phone.
 *
 * Datetimes are written as `Instant.toString()` (UTC, `Z`) and read with [parseInstant], which also
 * takes the Flutter app's millisecond strings and offsets the server may send. Comparisons are done on
 * instants, never on strings.
 */
class GymStore(private val db: PowerSyncDatabase, private val clock: Clock, private val zoneOf: () -> ZoneId) {
    /** A fixed zone (tests). The app passes `{ ZoneId.systemDefault() }`, read at every use (M3). */
    constructor(db: PowerSyncDatabase, clock: Clock, zone: ZoneId) : this(db, clock, { zone })

    private val zone: ZoneId get() = zoneOf()
    private val log: Logger = Logger.getLogger(GymStore::class.java.name)

    private data class SessionCandidate(val id: String, val start: Instant?, val end: String?, val date: String?)

    private val sessionColumns = "id, datetime_start, datetime_end, date, notes"

    private fun candidate(c: SqlCursor) = SessionCandidate(
        id = c.getString("id"),
        start = c.getStringOptional("datetime_start")?.let(::parseInstant),
        end = c.getStringOptional("datetime_end"),
        date = c.getStringOptional("date"),
    )

    /**
     * Flutter's log-time rule (wger-project/flutter 2.1.1 `workout_logs_repository._sessionIdFor`,
     * controller ruling T13-session), per routine: the most recently started session that is still
     * OPEN (no end) and started at most 5 h before [now]; else an open session without a start time
     * dated [now]'s local day; else null. A session with `datetime_end` is never returned for new
     * logging: a finished day stays read-only (see [finishedToday]) and Flutter would not reuse it
     * either, so both clients never log into different sessions. Watch stop sessions are never returned.
     *
     * Clock skew (W-9): a start up to [CLOCK_SKEW] after [now] still counts as started. An end counts
     * whatever its time: a phone whose clock runs ahead ends a session "in the future", and reopening
     * it would break the never-log-into-an-ended-session rule (e2e 20261026-183742). Residual (T13 N2):
     * Flutter itself may log into a session whose end covers its log time. Known limit: the timeless match needs the local-only
     * `date` column, which only this watch writes; a timeless session made elsewhere (wger web, by
     * hand) is never matched here, and the watch opens its own. Watch and Flutter gym mode always write
     * a start, so only hand-made sessions are affected.
     */
    suspend fun reusableSession(routineId: Long, now: Instant = clock.instant()): String? =
        pick(db.getAll(reusableSql, listOf(routineId, "$STOP_NOTES_PREFIX%"), ::candidate), now)

    /** This routine's sessions on [now]'s local day that have ended, newest first (the read-only check). */
    suspend fun finishedToday(routineId: Long, now: Instant = clock.instant()): List<String> {
        val today = now.atZone(zone).toLocalDate()
        return db.getAll(reusableSql, listOf(routineId, "$STOP_NOTES_PREFIX%"), ::candidate)
            .filter { ended(it) && onDate(it, today) }
            .sortedByDescending { it.start ?: Instant.MIN }
            .map { it.id }
    }

    private val reusableSql =
        "SELECT $sessionColumns FROM manager_workoutsession WHERE routine_id = ? AND coalesce(notes, '') NOT LIKE ?"

    /** Whether the session has ended: it has an end, whatever its time (also one ahead of the watch's clock). */
    private fun ended(s: SessionCandidate): Boolean = !s.end.isNullOrEmpty()

    private fun pick(sessions: List<SessionCandidate>, now: Instant): String? {
        val today = now.atZone(zone).toLocalDate()
        val open = sessions.filter { !ended(it) }
        return open
            .filter {
                it.start != null && !it.start.isAfter(now.plus(CLOCK_SKEW)) &&
                    Duration.between(it.start, now) <= SESSION_MAX_DURATION
            }
            .maxByOrNull { it.start!! }?.id
            ?: open.firstOrNull { it.start == null && it.date?.take(10) == today.toString() }?.id
    }

    /**
     * The session to log into for [day]: [reusableSession], else a new one with `routine_id`,
     * `day_id` (what makes `need_logs_to_advance` days advance) and `date` = the local start date.
     * Sessions are not tagged; their logs are. Check and insert run in one write transaction.
     */
    suspend fun startOrJoin(day: DayPlan, now: Instant = clock.instant()): String = db.writeTransactionAsync { tx ->
        pick(tx.getAllAsync(reusableSql, listOf(day.routineId, "$STOP_NOTES_PREFIX%"), ::candidate), now)
            ?: uuid7(now.toEpochMilli()).also { id ->
                tx.executeAsync(
                    "INSERT INTO manager_workoutsession (id, routine_id, day_id, impression, datetime_start, date) " +
                        "VALUES (?, ?, ?, '2', ?, ?)",
                    listOf(id, day.routineId, day.dayId, now.toString(), now.atZone(zone).toLocalDate().toString()),
                )
            }
    }

    /**
     * A session's local date: the local-only `date` column when this watch wrote it (the date intended
     * at the time), else its start in the current zone. wger has no `date` on sessions (2.7), so a row
     * synced down from the server carries only `datetime_start`.
     */
    private fun onDate(s: SessionCandidate, localDate: LocalDate): Boolean =
        s.date?.take(10)?.let { it == localDate.toString() }
            ?: (s.start?.atZone(zone)?.toLocalDate() == localDate)

    /** The session's start and end (null when unset or unreadable). */
    suspend fun sessionTimes(sessionId: String): Pair<Instant?, Instant?> = db.getOptional(
        "SELECT datetime_start, datetime_end FROM manager_workoutsession WHERE id = ?", listOf(sessionId),
    ) { c -> c.getStringOptional("datetime_start")?.let(::parseInstant) to c.getStringOptional("datetime_end")?.let(::parseInstant) }
        ?: (null to null)

    /** Whether the session has a log for [slotEntryId]. */
    suspend fun hasLog(sessionId: String, slotEntryId: Long): Boolean = db.getOptional(
        "SELECT 1 FROM manager_workoutlog WHERE session_id = ? AND slot_entry_id = ? LIMIT 1", listOf(sessionId, slotEntryId),
    ) { 1 } != null

    /**
     * One set (or one timed block) as a `manager_workoutlog` with every column the coach reads back:
     * routine, iteration, slot entry, exercise, units, targets from the plan. Id = [uuid7Tagged].
     */
    suspend fun logSet(
        sessionId: String,
        day: DayPlan,
        entry: SlotEntryPlan,
        reps: Double?,
        repsUnit: Int?,
        weight: Double?,
        weightUnit: Int?,
        rir: Double?,
        at: Instant,
    ): String {
        val id = uuid7Tagged(at.toEpochMilli())
        db.execute(
            "INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id, iteration, " +
                "repetitions, repetitions_unit_id, repetitions_target, weight, weight_unit_id, weight_target, rir, rir_target, date) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                id, sessionId, entry.exerciseId, day.routineId, entry.slotEntryId, day.iteration,
                reps, repsUnit, entry.target.reps, weight, weightUnit, entry.target.weight, rir, entry.target.rir,
                at.toString(),
            ),
        )
        return id
    }

    /**
     * Corrects the logged row [logId] of [sessionId] in place: one fixed `UPDATE` (one `PATCH` of the changed
     * columns) when the row still has the units the draft was opened with, else nothing is written.
     */
    suspend fun updateLog(
        sessionId: String,
        logId: String,
        expectedWeightUnit: Int?,
        expectedRepsUnit: Int?,
        change: LogChange,
    ): LogUpdate = db.writeTransactionAsync { tx ->
        val current = tx.getOptionalAsync(
            "SELECT repetitions, weight, rir FROM manager_workoutlog " +
                "WHERE id = ? AND session_id = ? AND weight_unit_id IS ? AND repetitions_unit_id IS ?",
            listOf(logId, sessionId, expectedWeightUnit, expectedRepsUnit),
        ) { c -> Triple(c.getDoubleOptional("repetitions"), c.getDoubleOptional("weight"), c.getDoubleOptional("rir")) }
            ?: return@writeTransactionAsync LogUpdate.MISSING
        val differs = (change.reps != null && change.reps != current.first) ||
            (change.weight != null && change.weight != current.second) ||
            (change.rir != null && change.rir != current.third)
        if (!differs) return@writeTransactionAsync LogUpdate.UNCHANGED
        tx.executeAsync(
            "UPDATE manager_workoutlog SET repetitions = coalesce(?, repetitions), weight = coalesce(?, weight), " +
                "rir = coalesce(?, rir) WHERE id = ? AND session_id = ? AND weight_unit_id IS ? AND repetitions_unit_id IS ?",
            listOf(change.reps, change.weight, change.rir, logId, sessionId, expectedWeightUnit, expectedRepsUnit),
        )
        LogUpdate.WRITTEN
    }

    /**
     * Sets `datetime_end`, unless the session already ends later (an older write never wins) or has an
     * end that cannot be parsed (left as is and logged). [marker] ([ENDED_IDLE]) is
     * appended to the session's `notes` in the same write transaction (existing text kept, never twice),
     * whatever happens to the end time.
     */
    suspend fun finish(sessionId: String, end: Instant, marker: String? = null) {
        db.writeTransactionAsync { tx ->
            val (current, notes) = tx.getOptionalAsync(
                "SELECT datetime_end, notes FROM manager_workoutsession WHERE id = ?", listOf(sessionId),
            ) { c -> (c.getStringOptional("datetime_end") ?: "") to c.getStringOptional("notes") } ?: return@writeTransactionAsync
            if (marker != null && notes?.contains(marker) != true) {
                val text = if (notes.isNullOrEmpty()) marker else "$notes\n$marker"
                tx.executeAsync("UPDATE manager_workoutsession SET notes = ? WHERE id = ?", listOf(text, sessionId))
            }
            if (current.isNotEmpty() && parseInstant(current) == null) {
                // Never overwrite an end we cannot read: it might be later than ours.
                log.warning("finish: session $sessionId keeps unreadable datetime_end '$current'")
                return@writeTransactionAsync
            }
            val currentEnd = current.takeIf { it.isNotEmpty() }?.let(::parseInstant)
            if (currentEnd == null || currentEnd.isBefore(end)) {
                tx.executeAsync("UPDATE manager_workoutsession SET datetime_end = ? WHERE id = ?", listOf(end.toString(), sessionId))
            }
        }
    }

    /** The session's logs (watch and phone alike), oldest first, as they change. */
    fun sessionLogs(sessionId: String): Flow<List<LogRow>> = db.watch(
        "SELECT id, slot_entry_id, exercise_id, repetitions, weight, rir, date, weight_unit_id, repetitions_unit_id FROM manager_workoutlog WHERE session_id = ?",
        listOf(sessionId),
    ) { c ->
        LogRow(
            id = c.getString("id"),
            slotEntryId = c.getLongOptional("slot_entry_id"),
            exerciseId = c.getLongOptional("exercise_id") ?: 0,
            reps = c.getDoubleOptional("repetitions"),
            weight = c.getDoubleOptional("weight"),
            rir = c.getDoubleOptional("rir"),
            at = c.getStringOptional("date")?.let(::parseInstant) ?: Instant.EPOCH,
            weightUnit = c.getLongOptional("weight_unit_id")?.toInt(),
            repsUnit = c.getLongOptional("repetitions_unit_id")?.toInt(),
        )
    }.map { rows -> rows.sortedWith(compareBy({ it.at }, { it.id })) }
}

/** ISO instants as wger, Flutter and this app write them: `Z` or an offset, with or without fractions. */
fun parseInstant(s: String): Instant? =
    runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()
        ?: runCatching { Instant.parse(s) }.getOrNull()
        ?: runCatching { LocalDate.parse(s.take(10)).atStartOfDay(ZoneId.of("UTC")).toInstant() }.getOrNull()
