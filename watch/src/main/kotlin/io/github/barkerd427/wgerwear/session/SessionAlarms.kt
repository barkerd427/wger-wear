package io.github.barkerd427.wgerwear.session

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.barkerd427.wgerwear.App
import kotlinx.coroutines.launch

/**
 * The session's wake-up alarm (Task 9 fix R3): `ELAPSED_REALTIME_WAKEUP` for the next idle decision
 * (prompt, second buzz, idle end) and the rest end, so Doze or a sleeping CPU cannot stall them. The
 * decisions themselves stay on the elapsed clock in the view model (`tick()`).
 *
 * Exact alarms are not used: on API 33+ `SCHEDULE_EXACT_ALARM` is denied by default and must be granted
 * by the user, and `USE_EXACT_ALARM` is reserved by Play policy for alarm-clock and calendar apps, which a
 * fitness app is not. `setAndAllowWhileIdle` needs no permission and fires in Doze; its tolerance (the
 * system may defer it, at most about once per 9 minutes per app in deep Doze) is acceptable for a 30
 * minute idle rule and a 5 minute answer window. The rest end, which needs seconds, is also kept on time
 * by a partial wake lock for the rest's length (see [SessionController]).
 */
class SessionAlarms(
    private val context: Context,
    /** The talk-test recorder uses its own request code and action, so the two never replace each other's alarm. */
    private val requestCode: Int = 1,
    private val action: String = SessionReceiver.ACTION_TICK,
) {
    private val am = context.getSystemService(AlarmManager::class.java)

    private val pending: PendingIntent
        get() = PendingIntent.getBroadcast(
            context, requestCode,
            Intent(context, SessionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** [atElapsedRealtimeMs] on `SystemClock.elapsedRealtime`. */
    fun arm(atElapsedRealtimeMs: Long) {
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedRealtimeMs, pending)
    }

    fun cancel() = am.cancel(pending)
}

/** The alarm and the idle notification's actions (Continue / Finish) reach the session here. */
class SessionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        val done = goAsync()
        app.appScope.launch {
            try {
                when (intent.action) {
                    ACTION_TICK -> app.graph.sessions.onTick()
                    ACTION_CONTINUE -> app.graph.sessions.onIdleAction(continueSession = true)
                    ACTION_FINISH -> app.graph.sessions.onIdleAction(continueSession = false)
                    ACTION_RECORD_TICK -> app.graph.recorder.onTick()
                    ACTION_RECORD_CONTINUE -> app.graph.recorder.onIdleAction(continueRecording = true)
                    ACTION_RECORD_STOP -> app.graph.recorder.onIdleAction(continueRecording = false)
                }
            } finally {
                done.finish()
            }
        }
    }

    companion object {
        const val ACTION_TICK = "io.github.barkerd427.wgerwear.session.TICK"
        const val ACTION_CONTINUE = "io.github.barkerd427.wgerwear.session.CONTINUE"
        const val ACTION_FINISH = "io.github.barkerd427.wgerwear.session.FINISH"
        const val ACTION_RECORD_TICK = "io.github.barkerd427.wgerwear.record.TICK"
        const val ACTION_RECORD_CONTINUE = "io.github.barkerd427.wgerwear.record.CONTINUE"
        const val ACTION_RECORD_STOP = "io.github.barkerd427.wgerwear.record.STOP"
    }
}
