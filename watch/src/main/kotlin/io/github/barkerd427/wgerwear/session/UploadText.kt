package io.github.barkerd427.wgerwear.session

import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog

/** The end screen while anything is pending, and once nothing is. Never "Open wger…": that is notification 43's text only. */
const val SYNCING = "Syncing…"
const val ALL_UPLOADED = "Everything uploaded ✓"

/** How many sets wait, else that other workout data does; null when nothing waits. */
fun waitingLine(b: UploadBacklog): String? = when {
    b.sets > 0 -> if (b.sets == 1L) "1 set waiting to upload" else "${b.sets} sets waiting to upload"
    b.pending -> "Workout data waiting to upload"
    else -> null
}

/** What the server refused (parked, never retried); null for none. */
fun refusedLine(n: Long): String? = when {
    n <= 0 -> null
    n == 1L -> "1 item not accepted by the server"
    else -> "$n items not accepted by the server"
}

/** The home screen's lines: what waits, why it has not gone (only while pending), and what was refused. */
fun uploadLines(b: UploadBacklog, showProblem: Boolean = true): List<String> = listOfNotNull(
    waitingLine(b),
    if (showProblem && b.pending) b.problem?.words else null,
    refusedLine(b.rejected),
)

/** On the end screen only the server's own trouble is told: an unreachable server is the watch being away from a network. */
fun endScreenProblem(p: SyncProblem?): String? = when (p) {
    SyncProblem.SERVER_ERROR, SyncProblem.BAD_ANSWER -> p.words
    SyncProblem.UNREACHABLE, null -> null
}

/**
 * The end screen's lines: [SYNCING] while anything is pending (with a server problem in plain words, and the
 * refusals since Finish), [ALL_UPLOADED] once empty, else only the refusals since Finish ([f]'s baselines, on
 * both queues).
 */
fun finishUploadLines(b: UploadBacklog, f: FinishState?): List<String> {
    val newRefusals = if (f == null) {
        0L
    } else {
        (b.rejected - f.rejectedAtFinish).coerceAtLeast(0) + (b.hrRefused - f.hrRefusedAtFinish).coerceAtLeast(0)
    }
    val refused = refusedLine(newRefusals)
    // The Finish-time heart-rate step has not returned: its last bucket is not queued yet, so nothing is "uploaded".
    val waitingForHeartRate = f != null && !f.hrRecorded
    return when {
        b.pending || waitingForHeartRate -> listOfNotNull(SYNCING, endScreenProblem(b.problem), refused)
        newRefusals == 0L -> listOf(ALL_UPLOADED)
        else -> listOfNotNull(refused)
    }
}
