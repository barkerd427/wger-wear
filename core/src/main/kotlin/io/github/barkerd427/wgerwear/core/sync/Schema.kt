package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.internal.ConnectionContext
import com.powersync.db.schema.Column
import com.powersync.db.schema.Index
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table

/**
 * The watch's PowerSync schema.
 *
 * Synced: the three manager tables wger's publication syncs (core migration 0027), column names
 * copied from wger-project/flutter lib/database/powersync/tables/routines.dart. Day/slot/config
 * structure is NOT synced and comes over REST ([RoutineCache]).
 *
 * Local only (never uploaded, never in the CRUD queue):
 * - `routine_cache(id = routine id, json, fetched_at)`: the raw date-sequence-gym answer;
 * - `exercise_names(id = exercise id, name)`;
 * - `kv(id = key, value)`: small app state (`hr_category`, `hr_refused`, ...);
 * - `hr_buffer(id, session_id, kind, t, bpm, external_id, status)`: the HR queue (F5, F15). One row
 *   per stored (post-bucket) sample; `id` is the wger measurement row id and `external_id =
 *   uuid7(t)`, both minted on insert and never changed; `t` is epoch milliseconds (UTC);
 *   `status` is `pending` or `refused`.
 * - `upload_rejected(id = table/row id/ps_crud id, table_name, row_id, op, sent, error, status, at)`: CRUD uploads the
 *   server refused with a 200 `{error}`, parked by [RejectedUploads] before their transaction completes.
 *
 * There is deliberately no `measurements_measurement` table: HR never goes through the PowerSync CRUD
 * queue (F15). PowerSync indexes cannot be UNIQUE, so `(session_id, kind, t)` uniqueness is enforced
 * by `HrSink.buffer`'s guarded insert; the index makes that check cheap.
 */
val wgerWatchSchema = Schema(
    Table(
        "manager_routine",
        listOf(
            Column.text("name"),
            Column.text("description"),
            Column.text("created"),
            Column.text("start"),
            Column.text("end"),
            Column.integer("is_template"),
            Column.integer("is_public"),
            Column.integer("fit_in_week"),
        ),
    ),
    Table(
        "manager_workoutsession",
        listOf(
            Column.integer("routine_id"),
            Column.integer("day_id"),
            Column.text("notes"),
            Column.text("impression"),
            Column.text("datetime_start"),
            Column.text("datetime_end"),
            Column.text("date"),
            Column.text("time_start"),
            Column.text("time_end"),
        ),
        indexes = listOf(Index.ascending("session_routine", listOf("routine_id"))),
    ),
    Table(
        "manager_workoutlog",
        listOf(
            Column.integer("exercise_id"),
            Column.integer("routine_id"),
            Column.text("session_id"),
            Column.integer("iteration"),
            Column.integer("slot_entry_id"),
            Column.real("rir"),
            Column.real("rir_target"),
            Column.real("repetitions"),
            Column.real("repetitions_target"),
            Column.integer("repetitions_unit_id"),
            Column.real("weight"),
            Column.real("weight_target"),
            Column.integer("weight_unit_id"),
            Column.text("date"),
        ),
        indexes = listOf(Index.ascending("log_session", listOf("session_id"))),
    ),
    Table.localOnly("routine_cache", listOf(Column.text("json"), Column.text("fetched_at"))),
    Table.localOnly("exercise_names", listOf(Column.text("name"))),
    Table.localOnly("kv", listOf(Column.text("value"))),
    Table.localOnly(
        "upload_rejected",
        listOf(
            Column.text("table_name"),
            Column.text("row_id"),
            Column.text("op"),
            Column.text("sent"),
            Column.text("error"),
            Column.integer("status"),
            Column.text("at"),
        ),
    ),
    Table.localOnly(
        "hr_buffer",
        listOf(
            Column.text("session_id"),
            Column.text("kind"),
            Column.integer("t"),
            Column.integer("bpm"),
            Column.text("external_id"),
            Column.text("status"),
        ),
        indexes = listOf(
            Index.ascending("hr_sample", listOf("session_id", "kind", "t")),
            Index.ascending("hr_status_t", listOf("status", "t")),
        ),
    ),
)

/** `kv` value for [key], or null. */
suspend fun kvGet(db: PowerSyncDatabase, key: String): String? =
    db.getOptional("SELECT value FROM kv WHERE id = ?", listOf(key)) { it.getString(0) ?: "" }

internal suspend fun ConnectionContext.kvGet(key: String): String? =
    getOptionalAsync("SELECT value FROM kv WHERE id = ?", listOf(key)) { it.getString(0) ?: "" }

/** Upsert; local-only views reject `INSERT OR REPLACE`, so update first and insert when nothing matched. */
internal suspend fun ConnectionContext.kvSet(key: String, value: String) {
    if (getOptionalAsync("SELECT 1 FROM kv WHERE id = ?", listOf(key)) { 1 } != null) {
        executeAsync("UPDATE kv SET value = ? WHERE id = ?", listOf(value, key))
    } else {
        executeAsync("INSERT INTO kv (id, value) VALUES (?, ?)", listOf(key, value))
    }
}

suspend fun kvSet(db: PowerSyncDatabase, key: String, value: String) {
    db.writeTransactionAsync { it.kvSet(key, value) }
}
