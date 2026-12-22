package io.github.barkerd427.wgerwear.session

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.SessionViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/**
 * A current routine with a strength day today, as sync and the routine cache leave them. Its description
 * keeps an old `[coach-watch ...]` line: the watch ignores it, so a session opens on the set screen.
 */
suspend fun seedStrengthToday(g: Graph, sets: Int = 3) {
    val today = LocalDate.now(ZoneId.systemDefault())
    g.db.execute(
        "INSERT INTO manager_routine (id, name, description, created, start, \"end\", is_template) VALUES ('7', 'r', ?, ?, ?, ?, 0)",
        listOf("[coach-watch rir_min=0 check=1 kid=1]", Instant.now().minusSeconds(86_400).toString(), today.minusDays(1).toString(), today.plusDays(7).toString()),
    )
    val plan = """[{"iteration":1,"date":"$today","label":"Push A","day":{"id":21,"name":"Push A","is_rest":false,"description":""},
        "slots":[{"sets":[{"slot_entry_id":300,"exercise":73,"sets":$sets,"repetitions":"8","repetitions_unit":1,"weight":"60",
        "weight_unit":1,"rir":"2","rest":"120","type":"normal","comment":""}]}]}]"""
    g.db.execute("INSERT INTO routine_cache (id, json, fetched_at) VALUES ('7', ?, ?)", listOf(plan, Instant.now().toString()))
    g.db.execute("INSERT INTO exercise_names (id, name) VALUES ('73', 'Bench press')")
}

/**
 * As [seedStrengthToday] (routine 7, day "Push A") with three exercises in plan order: 300 / 73 "Bench press",
 * 301 / 74 "Seated cable row", 302 / 75 "Overhead press"; 3 sets of 10 at 135 lb each, rest 120 s.
 */
suspend fun seedThreeExercisesToday(g: Graph) {
    val today = LocalDate.now(ZoneId.systemDefault())
    g.db.execute(
        "INSERT INTO manager_routine (id, name, description, created, start, \"end\", is_template) VALUES ('7', 'r', '', ?, ?, ?, 0)",
        listOf(Instant.now().minusSeconds(86_400).toString(), today.minusDays(1).toString(), today.plusDays(7).toString()),
    )
    fun slot(entry: Int, exercise: Int) = """{"sets":[{"slot_entry_id":$entry,"exercise":$exercise,"sets":3,"repetitions":"10",
        "repetitions_unit":1,"weight":"135","weight_unit":2,"rir":"2","rest":"120","type":"normal","comment":""}]}"""
    val plan = """[{"iteration":1,"date":"$today","label":"Push A","day":{"id":21,"name":"Push A","is_rest":false,"description":""},
        "slots":[${slot(300, 73)},${slot(301, 74)},${slot(302, 75)}]}]"""
    g.db.execute("INSERT INTO routine_cache (id, json, fetched_at) VALUES ('7', ?, ?)", listOf(plan, Instant.now().toString()))
    for ((id, name) in listOf(73 to "Bench press", 74 to "Seated cable row", 75 to "Overhead press")) {
        g.db.execute("INSERT INTO exercise_names (id, name) VALUES (?, ?)", listOf(id.toString(), name))
    }
}

fun grantSessionPermissions(context: Context) {
    val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
    val hr = if (Build.VERSION.SDK_INT >= 36) "android.permission.health.READ_HEART_RATE" else "android.permission.BODY_SENSORS"
    for (p in listOf(hr, "android.permission.ACTIVITY_RECOGNITION", "android.permission.POST_NOTIFICATIONS")) {
        ui.grantRuntimePermission(context.packageName, p)
    }
}

/** The page the wearer sees in [this]' strength session: the current exercise (what a tap on the screen names). */
fun SessionViewModel.shownPage(): Int = (state.value as? SessionState.Strength)?.workout?.current ?: 0

fun shell(cmd: String): String {
    val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
    return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
}

suspend fun until(what: String, timeoutMs: Long = 10_000, cond: suspend () -> Boolean) {
    try {
        withTimeout(timeoutMs) { while (!cond()) delay(100) }
    } catch (e: Exception) {
        throw AssertionError("timed out waiting for $what", e)
    }
}
