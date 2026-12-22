package io.github.barkerd427.wgerwear

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Whether the person is looking at the app, has the screen off in it, or has left it. */
enum class Presence { VISIBLE, SCREEN_OFF, LEFT }

enum class PresenceEvent { STARTED, STOPPED_INTERACTIVE, STOPPED_NON_INTERACTIVE, FINISHED, SCREEN_ON_NOT_STARTED }

/**
 * A screen turning off in the app is not leaving it (the app is shown again when the screen wakes). Leaving is
 * the activity stopping with the screen on, finishing, or the screen waking to something other than the app
 * (the watch face).
 */
fun presenceStep(p: Presence, e: PresenceEvent): Presence = when (e) {
    PresenceEvent.STARTED -> Presence.VISIBLE
    PresenceEvent.STOPPED_INTERACTIVE, PresenceEvent.FINISHED -> Presence.LEFT
    PresenceEvent.STOPPED_NON_INTERACTIVE -> Presence.SCREEN_OFF
    PresenceEvent.SCREEN_ON_NOT_STARTED -> if (p == Presence.SCREEN_OFF) Presence.LEFT else p
}

/**
 * Tracks [Presence] from the activity lifecycle and the screen-on broadcast. Only `MainActivity` exists, so one
 * started-count suffices. [state] starts as [Presence.LEFT] (a process nobody has looked at).
 */
class PresenceTracker(
    private val context: Context,
    private val scope: CoroutineScope,
    private val interactive: () -> Boolean = { context.getSystemService(PowerManager::class.java)?.isInteractive == true },
) {
    private val _state = MutableStateFlow(Presence.LEFT)
    val state: StateFlow<Presence> = _state.asStateFlow()

    private var started = 0
    private var screenOnWatch: Job? = null

    fun onEvent(e: PresenceEvent) {
        _state.update { presenceStep(it, e) }
    }

    /** Hooks [app]'s activity lifecycle and the screen-on broadcast; closing it unhooks them. */
    fun register(app: Application): AutoCloseable {
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                synchronized(this@PresenceTracker) { started++ }
                screenOnWatch?.cancel()
                onEvent(PresenceEvent.STARTED)
            }

            override fun onActivityStopped(activity: Activity) {
                val none = synchronized(this@PresenceTracker) { --started <= 0 }
                if (!none) return
                onEvent(
                    when {
                        activity.isFinishing -> PresenceEvent.FINISHED
                        interactive() -> PresenceEvent.STOPPED_INTERACTIVE
                        else -> PresenceEvent.STOPPED_NON_INTERACTIVE
                    },
                )
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // The screen woke: no activity started within the grace means it woke to something else.
                screenOnWatch?.cancel()
                screenOnWatch = scope.launch {
                    delay(SCREEN_ON_GRACE_MS)
                    onEvent(PresenceEvent.SCREEN_ON_NOT_STARTED)
                }
            }
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED)
        return AutoCloseable {
            app.unregisterActivityLifecycleCallbacks(callbacks)
            app.unregisterReceiver(receiver)
            screenOnWatch?.cancel()
        }
    }

    private companion object {
        const val SCREEN_ON_GRACE_MS = 3_000L
    }
}
