package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.entry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaTest {
    @Test
    fun schemaHasNoSafetyBlockTable() {
        // PowerSync 1.15.2: `Table` has no `localOnly` property; the flag lives in `Table.options` (`TableOptions.localOnly`).
        assertEquals(
            setOf("routine_cache", "exercise_names", "kv", "hr_buffer", "upload_rejected"),
            wgerWatchSchema.tables.filter { it.options.localOnly }.map { it.name }.toSet(),
        )
    }

    /** A 0.1.1 database (safety_block rows, a stop_session kv entry) upgrades in place and starts a session. */
    @Test
    fun anOldInstallUpgradesAndStartsASession() = runBlocking {
        val oldSchema = Schema(
            wgerWatchSchema.tables + Table.localOnly(
                "safety_block", listOf(Column.text("subject"), Column.text("date"), Column.text("at")),
            ),
        )
        val db = PowerSyncDatabase.inMemory(oldSchema, this)
        try {
            db.execute("INSERT INTO safety_block (id, subject, date, at) VALUES ('1', 'sub', '2026-11-01', '2026-11-01T13:00:00Z')")
            db.execute("INSERT INTO kv (id, value) VALUES (?, ?)", listOf("stop_session:2026-11-01", "some-old-id"))
            db.updateSchema(wgerWatchSchema)
            val now = Instant.parse("2026-11-01T14:00:00Z")
            val zone = ZoneId.of("America/New_York")
            val store = GymStore(db, MutableClock(now, zone), zone)
            val day = DayPlan(
                routineId = 7, dayId = 21, iteration = 2, date = LocalDate.parse("2026-11-01"), label = "Push",
                isRest = false, description = "", entries = listOf(entry(id = 300, exerciseId = 73, weight = 60.0)),
            )
            val id = store.startOrJoin(day, now)
            // The proof is that `updateSchema` succeeded over a table that no longer exists and a start then works;
            // `startOrJoin` never read the kv entry, so this id check is a sanity check only.
            assertTrue(id.isNotEmpty())
            assertEquals(1L, db.get("SELECT count(*) FROM manager_workoutsession") { it.getLong(0)!! })
        } finally {
            db.close()
        }
    }

    /** A 0.2.0 database has no upload_rejected table; the new schema adds it in place. */
    @Test
    fun aV020InstallGainsTheRejectedTable() = runBlocking {
        val db = PowerSyncDatabase.inMemory(Schema(wgerWatchSchema.tables.filter { it.name != "upload_rejected" }), this)
        try {
            db.execute("INSERT INTO kv (id, value) VALUES ('x', '1')")
            db.updateSchema(wgerWatchSchema)
            val rejected = RejectedUploads(db, MutableClock(Instant.parse("2026-11-01T10:00:00Z")))
            rejected.park(CrudRejection("k", "manager_workoutsession", "s1", "PUT", "{}", "e", 200))
            assertEquals(1L, rejected.count())
            assertEquals("1", kvGet(db, "x"))
        } finally {
            db.close()
        }
    }
}
