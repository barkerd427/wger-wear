package io.github.barkerd427.wgerwear.session

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.MainActivity
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import io.github.barkerd427.wgerwear.R

/**
 * The foreground service (type `health`) that keeps a session alive with the screen off, shown as an
 * ongoing activity with the day's label and the elapsed time. The session itself (view model, HR,
 * connection) lives in [SessionController]; this service only holds the process in the foreground
 * while a session runs. It is started only when a `health` prerequisite permission is granted
 * (`fgsPermitted`, M5); a refused start is still caught, and the session goes on in the app.
 */
/** What the ongoing activity shows: a session's day label, or the talk-test recording (Task 10). */
data class Ongoing(val label: String, val startedElapsedMs: Long, val text: String)

/**
 * W-7 (T10 N2): what the service shows and how many `startForegroundService()` calls are still
 * unanswered; Task 6: who owns it (a token per start) and whether it really went foreground. Each
 * pending start must be answered with `startForeground()` by `onStartCommand`, so the service is never
 * stopped from outside while any start is pending; an answer stops the service only when nothing is
 * current and no other start is pending. Thread-safe.
 */
class StartLedger {
    private var current: Ongoing? = null
    private var pending = 0

    /** The token of whoever requested the last start (a session or a recording); tokens are never reused. */
    private var owner = 0L
    private var foreground = false
    private var next = 0L

    /** A start was requested for [ongoing] (before `startForegroundService()`). Returns its owner token. */
    @Synchronized fun requested(ongoing: Ongoing): Long {
        current = ongoing
        pending++
        owner = ++next
        foreground = false
        return owner
    }

    /** `startForegroundService()` threw: that start will never be answered. */
    @Synchronized fun failed() {
        if (pending > 0) pending--
    }

    /**
     * The owner of [token] ended. True when the service may be stopped from outside now (no start
     * pending). A stale token (a newer owner requested a start since) changes nothing and returns false.
     */
    @Synchronized fun stopped(token: Long): Boolean {
        if (token != owner) return false
        current = null
        foreground = false
        return pending == 0
    }

    /** Whether [token] owns the service and its start was answered with `startForeground()`. */
    @Synchronized fun isForeground(token: Long): Boolean = token == owner && foreground && current != null

    /** Changes what [token]'s foreground service shows; null (nothing changed) unless [isForeground]. */
    @Synchronized fun update(token: Long, text: String): Ongoing? {
        if (!isForeground(token)) return null
        return current?.copy(text = text)?.also { current = it }
    }

    /** Tests only: whatever owns the service ended. */
    @Synchronized fun stoppedForTest(): Boolean {
        current = null
        foreground = false
        return pending == 0
    }

    /** `onStartCommand`: what to show, and whether any start is pending (false: a restart without a request). */
    @Synchronized fun answering(): Pair<Ongoing?, Boolean> = current to (pending > 0)

    /**
     * After `startForeground()` ([ok]) or its refusal: one start answered; the owner is foreground when it
     * succeeded. True when the service should stop itself (nothing current, nothing pending).
     */
    @Synchronized fun answered(ok: Boolean): Boolean {
        if (pending > 0) pending--
        foreground = ok && current != null
        return current == null && pending == 0
    }
}

class SessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startCommands.incrementAndGet()
        val (active, wasRequested) = ledger.answering()
        if (active == null && !wasRequested) {
            // Restarted without a session or recording (e.g. after the process died): end our leftover exercise (fix I2).
            val app = application as App
            app.appScope.launch { app.graph.sessions.reconcile() }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Task 10 fix: a startForegroundService() must be answered with startForeground() even when the
        // session or recording ended meanwhile (a Stop within milliseconds), and nothing may stop the
        // service from outside until it has: the system kills the app otherwise. Until then the start is
        // counted as pending (so [stop] only clears `current`); a stop that came meanwhile is completed here.
        // W-7: pending starts are counted, and stopSelf(startId) never stops a start that arrived later.
        val ok = try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(this, active ?: Ongoing("wger", SystemClock.elapsedRealtime(), "Ending")),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH else 0,
            )
            true
        } catch (e: Exception) {
            // SecurityException without BODY_SENSORS / READ_HEART_RATE / ACTIVITY_RECOGNITION, or a
            // background-start refusal: the session continues in the app.
            Log.w("wger-wear", "session foreground start refused: ${e.javaClass.simpleName}")
            false
        }
        val stopNow = ledger.answered(ok)
        if (!ok || stopNow) {
            if (ok) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        const val NOTIFICATION_ID = 41
        const val CHANNEL = "session"

        /** What the ongoing activity shows and the starts not yet answered by onStartCommand (W-7). */
        private val ledger = StartLedger()

        /** Every `onStartCommand`, counted (tests prove the hold never starts the service again). */
        @VisibleForTesting
        val startCommands = AtomicInteger()

        /** Starts the service for [active]; returns its owner token (for [stop], [isForeground] and [update]). */
        fun start(context: Context, active: ActiveSession): Long =
            start(context, Ongoing(active.label, active.startedElapsedMs, "Workout in progress"))

        fun start(context: Context, ongoing: Ongoing): Long {
            val token = ledger.requested(ongoing)
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SessionService::class.java)) }
                .onFailure {
                    ledger.failed()
                    Log.w("wger-wear", "session service not started: ${it.javaClass.simpleName}")
                }
            return token
        }

        /**
         * The owner of [token] ended. A stale token (a newer session or recording owns the service) changes
         * nothing. A start not yet answered finishes itself in onStartCommand (startForeground, then stop):
         * stopping it now would crash the app with ForegroundServiceDidNotStartInTimeException.
         */
        fun stop(context: Context, token: Long) = synchronized(ledger) {
            if (ledger.stopped(token)) context.stopService(Intent(context, SessionService::class.java))
        }

        /** Whether [token] owns the service and it really went foreground (only then can a hold keep it). */
        fun isForeground(token: Long): Boolean = ledger.isForeground(token)

        /**
         * Changes the ongoing text of [token]'s foreground service, never starting it: notification 41 is
         * posted again. False (nothing changed) unless [token] owns a service that went foreground.
         */
        fun update(context: Context, token: Long, text: String): Boolean = synchronized(ledger) {
            val shown = ledger.update(token, text) ?: return@synchronized false
            val allowed = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (allowed) {
                try {
                    NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification(context, shown))
                } catch (e: RuntimeException) {
                    // The text is cosmetic: the hold (already holding its lock) must start regardless.
                    Log.w("wger-wear", "ongoing text not updated: ${e.javaClass.simpleName}")
                }
            }
            true
        }

        /** Tests only: clears whatever owner and stops the service (production always stops with its token). */
        @VisibleForTesting
        fun stopForTest(context: Context) = synchronized(ledger) {
            if (ledger.stoppedForTest()) context.stopService(Intent(context, SessionService::class.java))
        }

        private fun notification(context: Context, active: Ongoing): android.app.Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Workout session", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val builder = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_session)
                .setContentTitle(active.label)
                .setContentText(active.text)
                .setCategory(NotificationCompat.CATEGORY_WORKOUT)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            val status = Status.Builder()
                .addTemplate("#label# · #time#")
                .addPart("label", Status.TextPart(active.label))
                .addPart("time", Status.StopwatchPart(active.startedElapsedMs))
                .build()
            OngoingActivity.Builder(context, NOTIFICATION_ID, builder)
                .setStaticIcon(R.drawable.ic_session)
                .setTouchIntent(open)
                .setStatus(status)
                .build()
                .apply(context)
            return builder.build()
        }
    }
}
