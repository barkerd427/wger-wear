package io.github.barkerd427.wgerwear.session

import android.util.Log
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** How often the visible end screen asks for an upload while rows are pending. */
const val END_SCREEN_KICK_EVERY_MS = 30_000L

/**
 * While rows are [pending] and no hold runs ([holding]; the hold uploads itself), asks for an upload
 * ([kick]) at once and then every [everyMs]. Runs until cancelled (the screen leaving the resumed state).
 * A failed kick is logged by class name and the loop goes on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun syncWhileVisible(
    pending: Flow<Boolean>,
    holding: Flow<Boolean>,
    everyMs: Long = END_SCREEN_KICK_EVERY_MS,
    kick: suspend () -> Unit,
) {
    combine(pending, holding) { p, h -> p && !h }.distinctUntilChanged().collectLatest { due ->
        if (!due) return@collectLatest
        while (true) {
            try {
                kick()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("wger-wear", "end screen kick failed: ${e.javaClass.simpleName}")
            }
            delay(everyMs)
        }
    }
}
