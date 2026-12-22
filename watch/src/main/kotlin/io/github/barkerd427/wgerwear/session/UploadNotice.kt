package io.github.barkerd427.wgerwear.session

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.MainActivity
import io.github.barkerd427.wgerwear.Presence
import io.github.barkerd427.wgerwear.R
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * The upload notice: [armed] at Finish (or Stop) with a new [serial]; [holdOver] once that finish's hold ended
 * (told by `holdEnded(serial)`); [posted] once it was shown for that finish. The serial survives resets, so a
 * stale hold's end never counts for a newer finish.
 */
data class NoticeState(val armed: Boolean = false, val holdOver: Boolean = false, val posted: Boolean = false, val serial: Long = 0)

enum class NoticeAction { NONE, POST, CANCEL }

/** A new Finish or Stop: the notice may be posted once, after its hold ended. */
fun armed(s: NoticeState): NoticeState = NoticeState(armed = true, holdOver = false, posted = false, serial = s.serial + 1)

/** A new session or recording starts: nothing posts until it finishes. */
fun disarmed(s: NoticeState): NoticeState = s.copy(armed = false)

/** The hold of finish [serial] ended; a stale serial (an older finish) or an unarmed state changes nothing. */
fun holdEnded(s: NoticeState, serial: Long): NoticeState = if (s.armed && s.serial == serial) s.copy(holdOver = true) else s

/**
 * What to do now. Nothing pending clears the notice (and keeps the arm). Otherwise it is posted once per Finish, after that
 * finish's hold ended, while nothing runs and the person has left the app.
 */
fun noticeStep(s: NoticeState, pending: Boolean, left: Boolean, active: Boolean): Pair<NoticeState, NoticeAction> = when {
    // Nothing pending clears the notice only: the arm (and its hold) stays, since rows may be queued during the hold.
    !pending -> s.copy(posted = false) to if (s.posted) NoticeAction.CANCEL else NoticeAction.NONE
    s.armed && s.holdOver && left && !active && !s.posted -> s.copy(armed = false, holdOver = false, posted = true) to NoticeAction.POST
    else -> s to NoticeAction.NONE
}

/** What the controllers call: Finish or Stop arms the notice, the hold's end releases it, a start disarms it. */
interface NoticeHooks {
    /** Returns the serial of this finish; pass it to [holdEnded]. */
    fun arm(): Long
    fun holdEnded(serial: Long)
    fun disarm()

    companion object {
        val NONE: NoticeHooks = object : NoticeHooks {
            override fun arm(): Long = 0
            override fun holdEnded(serial: Long) = Unit
            override fun disarm() = Unit
        }
    }
}

data class NoticeInputs(
    val backlog: Flow<UploadBacklog>,
    val presence: Flow<Presence>,
    val active: Flow<Boolean>,
)

fun noticeInputs(g: Graph, presence: StateFlow<Presence>): NoticeInputs = NoticeInputs(g.backlog.watch(), presence, g.active)

/**
 * Notification 43, "Open wger to finish uploading": posted when the hold ends with rows still pending and the
 * person has left the app; dismissible, not ongoing. Cleared when nothing is pending. [armed] lives in memory:
 * if the process dies during the hold no notice is posted, and the persisted kick still uploads. The cold-start
 * [initial] state (`posted = true`) makes the first step cancel a stale notice when nothing is pending.
 */
class UploadNotice(
    private val context: Context,
    private val inputs: NoticeInputs,
    initial: NoticeState = NoticeState(posted = true),
    private val retryDelayMs: Long = 5_000,
) : NoticeHooks {
    private val state = MutableStateFlow(initial)

    /** Bumped by [arm] and [disarm] so [watch] runs the step again (the step's own changes do not). */
    private val nudge = MutableStateFlow(0)

    /** Completed after the first step ran (a test waits for it before it relies on the app's watcher being done). */
    @VisibleForTesting
    val firstStep = CompletableDeferred<Unit>()

    override fun arm(): Long {
        val serial = state.updateAndGet(::armed).serial
        nudge.update { it + 1 }
        return serial
    }

    override fun holdEnded(serial: Long) {
        state.update { holdEnded(it, serial) }
        nudge.update { it + 1 }
    }

    override fun disarm() {
        state.update(::disarmed)
        nudge.update { it + 1 }
    }

    /**
     * Watches the inputs for as long as it is collected (the app scope). An input that throws (a database
     * error) is logged by class name and watched again after [retryDelayMs]; cancellation ends it.
     */
    suspend fun watch() {
        while (true) {
            try {
                watchOnce()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("wger-wear", "upload notice input failed: ${e.javaClass.simpleName}")
                delay(retryDelayMs)
            }
        }
    }

    private suspend fun watchOnce() {
        val pending = inputs.backlog.map { it.pending }.distinctUntilChanged()
        combine(pending, inputs.presence, inputs.active, nudge) { p, pr, a, _ ->
            Inputs(pending = p, left = pr == Presence.LEFT, active = a)
        }.collectLatest { i ->
            var action = NoticeAction.NONE
            state.update { s ->
                val (next, a) = noticeStep(s, i.pending, i.left, i.active)
                action = a
                next
            }
            try {
                when (action) {
                    NoticeAction.POST -> post()
                    NoticeAction.CANCEL -> NotificationManagerCompat.from(context).cancel(ID)
                    NoticeAction.NONE -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("wger-wear", "upload notice $action failed: ${e.javaClass.simpleName}")
            }
            firstStep.complete(Unit)
        }
    }

    private data class Inputs(val pending: Boolean, val left: Boolean, val active: Boolean)

    private fun post() {
        val allowed = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return
        val nm = NotificationManagerCompat.from(context)
        nm.createNotificationChannel(NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("Uploads").build())
        val open = PendingIntent.getActivity(
            context, REQUEST_CODE, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_session)
            .setContentText(TEXT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(ID, n)
    }

    companion object {
        const val ID = 43
        const val CHANNEL = "uploads"
        const val TEXT = "Open wger to finish uploading"
        private const val REQUEST_CODE = 6
    }
}
