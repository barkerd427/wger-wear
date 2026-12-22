package io.github.barkerd427.wgerwear.tile

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.work.KickFrom
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future

/**
 * The "today" tile (Task 10): today's plan summary only ([tileModel]); its one button opens the app
 * (START with `start_today=true`, else OPEN), so the tile itself never starts a session or anything
 * else. Freshness 30 min ([TILE_FRESHNESS]); a request that finds the routine cache older than 1 h
 * (or none) enqueues the `SyncWorker` one-shot, at most once per 15 min, and any view while an upload
 * is pending does too ([shouldEnqueueTileSync]); the sync updates the tile when it is done.
 *
 * Accounts: signed out (or a sign-in needed) shows "Sign in" and nothing of any plan. Every account
 * change (`Graph.signedIn`, `signOut`, `resetSignIn`) and every auth state change calls
 * `Graph.requestTileUpdate`, which asks the system for a new tile at once, and a request whose read
 * overlapped an account switch (the account epoch moved) is read again, so the previous account's plan
 * is never shown after a switch.
 */
open class TodayTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> =
        scope.future { tileFor(currentModel()) }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        scope.future { ResourceBuilders.Resources.Builder().setVersion(TILE_RESOURCES_VERSION).build() }

    /** The model for the app's graph; refreshes an old routine cache. Test seam: overridden by the smoke test. */
    protected open suspend fun currentModel(): TileModel {
        val g = (applicationContext as App).graph
        val model = modelFor(g)
        try {
            val now = g.clock.instant()
            val prefs = applicationContext.getSharedPreferences(PREFS, MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST_SYNC, -1L).takeIf { it >= 0 }?.let(Instant::ofEpochMilli)
            val pending = g.backlog.read().pending
            if (g.signedIn && shouldEnqueueTileSync(cacheFetchedAt(g), last, now, pending)) {
                prefs.edit { putLong(KEY_LAST_SYNC, now.toEpochMilli()) }
                g.kicker.kick(KickFrom.TILE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i("wger-wear", "tile refresh check failed: ${e.javaClass.simpleName}")
        }
        return model
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "tile"
        private const val KEY_LAST_SYNC = "last_sync_enqueued_ms"
        private val SIGNED_OUT = tileModel(Today.NoPlan(), done = false, signedIn = false)

        /** Asks the system to request the tile again (the account or today's plan changed). */
        fun requestUpdate(context: Context) {
            runCatching { getUpdater(context).requestUpdate(TodayTileService::class.java) }
        }

        /**
         * Today's tile for [g]: signed out shows nothing of any plan. A read that overlaps an account
         * switch is repeated; if the account keeps changing the tile shows the signed-out model.
         */
        suspend fun modelFor(g: Graph): TileModel {
            repeat(3) {
                val epoch = g.accountGate.epoch.value
                val model = read(g)
                if (g.accountGate.epoch.value == epoch) return model
            }
            return SIGNED_OUT
        }

        private suspend fun read(g: Graph): TileModel {
            if (!g.tokenManager.ready.value) {
                try {
                    g.tokenManager.load()
                } catch (e: IOException) {
                    return SIGNED_OUT // the token store is busy: show nothing of a plan; the app explains
                }
            }
            if (!g.signedIn) return SIGNED_OUT
            val view = g.todayReader.read()
            return tileModel(view.today, view.done, signedIn = true, firstExercise = view.firstExercise)
        }

        /** When the current routine's plan was fetched (null: none cached, or no current routine). */
        suspend fun cacheFetchedAt(g: Graph): Instant? {
            val id = g.todayReader.currentRoutineId() ?: return null
            return g.routineCache.cachedPlan(id)?.second
        }
    }
}
