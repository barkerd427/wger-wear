package io.github.barkerd427.wgerwear.session

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.barkerd427.wgerwear.MainActivity
import io.github.barkerd427.wgerwear.R

/**
 * The idle prompt as a high-priority notification (Task 9 fix R5), so it is seen with the screen off
 * and answered from the notification: "Continue" or "Finish" (both through [SessionReceiver]).
 */
object IdleNotification {
    const val ID = 42
    const val CHANNEL = "session-idle"
    const val TITLE = "Still training?"
    const val TEXT = "No answer in 5 minutes ends the session at your last activity."

    fun show(context: Context) = show(context, TITLE, TEXT, "Continue" to SessionReceiver.ACTION_CONTINUE, "Finish" to SessionReceiver.ACTION_FINISH)

    /** The same prompt for another mode (the talk-test recording): its own text and actions. */
    fun show(context: Context, title: String, text: String, positive: Pair<String, String>, negative: Pair<String, String>) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Workout idle check", NotificationManager.IMPORTANCE_HIGH))
        fun action(a: String, code: Int) = PendingIntent.getBroadcast(
            context, code, Intent(context, SessionReceiver::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            context, 2, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_session)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(0, positive.first, action(positive.second, 3))
            .addAction(0, negative.first, action(negative.second, 4))
            .build()
        runCatching { nm.notify(ID, n) } // no POST_NOTIFICATIONS: the vibration still comes
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }
}
