package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase

/**
 * Removes everything the previous account left on the watch before another account signs in:
 * disconnects and clears the PowerSync database (synced rows and the unsent CRUD queue: sessions,
 * logs), then empties the local-only tables explicitly (`hr_buffer`, `upload_rejected`,
 * `routine_cache`, `exercise_names`, `kv`, which holds both queues' problem records), so nothing of theirs can upload under the new account. No table is kept across a
 * sign-out.
 */
suspend fun clearAccountData(db: PowerSyncDatabase) {
    // clearLocal = false leaves the local-only tables to the explicit clears below (no table is kept
    // across a sign-out; the explicit list is what the account-switch test pins).
    db.disconnectAndClear(clearLocal = false)
    db.writeTransactionAsync { tx ->
        for (table in listOf("hr_buffer", "upload_rejected", "routine_cache", "exercise_names", "kv")) tx.executeAsync("DELETE FROM $table")
    }
}
