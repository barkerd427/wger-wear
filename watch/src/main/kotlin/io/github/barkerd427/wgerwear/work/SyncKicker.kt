package io.github.barkerd427.wgerwear.work

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import io.github.barkerd427.wgerwear.core.model.STALE_AFTER

/** Why an upload is being asked for; [SyncWorker.kick] logs the name and [kickPolicy] decides what it may replace. */
enum class KickFrom { USER, APP_START, APP_OPEN, PLAN_STALE, TILE, HOLD_END, END_SCREEN }

/** The one seam every kick goes through. Production's is [WorkManagerKicker]; instrumented tests record. */
fun interface SyncKicker {
    suspend fun kick(from: KickFrom)
}

class WorkManagerKicker(context: Context) : SyncKicker {
    private val context = context.applicationContext

    override suspend fun kick(from: KickFrom) = SyncWorker.kick(context, from)
}

/**
 * What a kick does to the one-shot job. A running job is never replaced. A tile view or an app start
 * keeps a job waiting out its backoff, because the worker itself causes them (its `requestTileUpdate()`
 * comes back as a tile request; WorkManager starting the process runs `App.onCreate`), and replacing
 * would restart a failing run with no backoff. `KEEP` still replaces a finished job, so they start an
 * upload when nothing is scheduled. Every other kick replaces a waiting job and so undoes its backoff.
 */
fun kickPolicy(state: WorkInfo.State?, from: KickFrom): ExistingWorkPolicy = when {
    state == WorkInfo.State.RUNNING -> ExistingWorkPolicy.KEEP
    from == KickFrom.TILE || from == KickFrom.APP_START || from == KickFrom.PLAN_STALE -> ExistingWorkPolicy.KEEP
    else -> ExistingWorkPolicy.REPLACE
}

/**
 * What opening the app asks for. Pending rows upload now ([KickFrom.APP_OPEN], which replaces a waiting job).
 * Otherwise a stale plan is refreshed, but only when signed in, outside a workout, and at most once per
 * [STALE_AFTER] ([sinceLastStaleKickMs] is null before the first); it uses `KEEP`, so repeated opens offline
 * do not restart a backing-off job.
 */
fun appOpenKick(
    pending: Boolean,
    planStale: Boolean,
    workoutOpen: Boolean,
    signedIn: Boolean,
    sinceLastStaleKickMs: Long?,
): KickFrom? = when {
    pending -> KickFrom.APP_OPEN
    signedIn && planStale && !workoutOpen &&
        (sinceLastStaleKickMs == null || sinceLastStaleKickMs >= STALE_AFTER.toMillis()) -> KickFrom.PLAN_STALE
    else -> null
}
