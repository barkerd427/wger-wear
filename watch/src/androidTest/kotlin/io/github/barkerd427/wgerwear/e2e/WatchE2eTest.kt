package io.github.barkerd427.wgerwear.e2e

import android.util.Log
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.powersync.db.getLong
import io.github.barkerd427.wgerwear.BuildConfig
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.AuthState
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.TodayReader
import io.github.barkerd427.wgerwear.core.sync.kvGet
import io.github.barkerd427.wgerwear.core.uuid.isWatchTagged
import io.github.barkerd427.wgerwear.home.HomeRoute
import io.github.barkerd427.wgerwear.home.HomeSource
import io.github.barkerd427.wgerwear.home.HomeUi
import io.github.barkerd427.wgerwear.home.homeUi
import io.github.barkerd427.wgerwear.record.RecordOpen
import io.github.barkerd427.wgerwear.session.ActiveSession
import io.github.barkerd427.wgerwear.session.OpenResult
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.shell
import io.github.barkerd427.wgerwear.session.shownPage
import io.github.barkerd427.wgerwear.session.until
import io.github.barkerd427.wgerwear.work.SyncWorker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The emulator end-to-end suite against the local wger dev stack (2.7.0 + the `device` source), run one
 * method at a time, in order, by family-assistant `scripts/watch-e2e/run.sh` through
 * `scripts/emulator-tests.sh` (the APKs stay installed, so the per-user database and token store carry
 * over from one method to the next). Skipped without `testUser`.
 *
 * `watchtest` (a coach-published strength week; seeded by `seed_routine.py`):
 * [signInDeviceGrantOrTestToken], [staleCacheShowsMayHaveChanged] (while today is still open),
 * [aWeightAbovePublishedMaxWeightLogsWithoutWarning], [strengthSessionLogsAllSetsWithTargets],
 * [workoutHrLandsInWgerAsDeviceMeasurements], [republishMidWeekSwitchesRoutine], [switchToPhoneAndBack],
 * [recordHrForTalkTest], [watchDbSize]; then, after `run.sh` switches the stack to stock 2.7.0 and
 * republishes, [hrSinkRefusedOnStockServer].
 * `watchtest2` (a zone-2 week, 3 minutes today): [signInDeviceGrantOrTestToken],
 * [zone2DayTimedWithSyntheticHr].
 *
 * Host-side halves (the sync CLI into the assistant DB, completion, calibration, the default-stream
 * probe) run in `run.sh` from what these tests leave in `files/e2e/out/`.
 */
@RunWith(AndroidJUnit4::class)
class WatchE2eTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var graph: Graph? = null
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private fun today(): LocalDate = LocalDate.now(zone)

    @After
    fun tearDown() {
        runBlocking { graph?.let { g -> runCatching { g.db.close() } } }
        scope.cancel()
    }

    private fun e2e(block: suspend (user: String) -> Unit) = runBlocking {
        val user = E2eArgs.user
        assumeTrue("needs scripts/watch-e2e/run.sh (testUser and the local stack)", user != null)
        // M5: this suite signs out, posts sessions and HR as testUser: only ever against a local stack
        val host = java.net.URI(E2eArgs.baseUrl).host
        assumeTrue("local wger only, not $host", host in setOf("10.0.2.2", "localhost", "127.0.0.1"))
        assumeTrue("the app's server must be the e2e server", java.net.URI(BuildConfig.WGER_BASE_URL).host == host)
        block(user!!)
    }

    private fun log(msg: String) = Log.i("WatchE2eTest", msg)

    /** The user's graph, already signed in by [signInDeviceGrantOrTestToken]. */
    private suspend fun signedIn(user: String): Graph {
        val g = E2eArgs.graph(scope, user).also { graph = it }
        g.tokenManager.load()
        check(g.signedIn) { "$user is not signed in: run signInDeviceGrantOrTestToken first" }
        return g
    }

    private suspend fun sync(g: Graph) = assertTrue("sync ran", SyncWorker.syncOnce(g))

    /** Sync runs until the watch's current routine is [routine] (the service replicates a new routine within seconds). */
    private suspend fun syncUntilRoutine(g: Graph, routine: Long) =
        until("routine $routine to reach the watch", 90_000) {
            sync(g)
            g.todayReader.currentRoutineId() == routine
        }

    private suspend fun open(g: Graph): ActiveSession {
        grantSessionPermissions(E2eArgs.context)
        val r = g.sessions.open()
        check(r is OpenResult.Opened) { "open: $r" }
        return r.session
    }

    private suspend fun drained(g: Graph, what: String = "the CRUD queue to upload") =
        until(what, 120_000) { g.db.getCrudBatch() == null && !g.db.currentStatus.uploading }

    /** Logs [n] sets (all when null) as planned, holding [holdMs] on each set screen; rests are skipped. */
    private suspend fun logSets(a: ActiveSession, n: Int?, holdMs: Long = 2_000) {
        var done = 0
        while (n == null || done < n) {
            until("a set or all done", 30_000) { a.vm.state.value.let { it is SessionState.Set || it is SessionState.AllDone } }
            if (a.vm.state.value is SessionState.AllDone) {
                check(n == null) { "all done after $done of $n sets" }
                return
            }
            delay(holdMs)
            a.vm.logSet(a.vm.shownPage())
            until("rest") { a.vm.state.value is SessionState.Rest }
            a.vm.skipRest()
            done++
        }
    }

    private fun homeShows(source: HomeSource, text: String) {
        compose.setContent { HomeRoute(source) }
        compose.waitUntil(20_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private suspend fun sessionLogs(g: Graph, sid: String): List<JsonObject> =
        g.rest("/api/v2/workoutlog/", "session" to sid, "limit" to 500).jsonObject.getValue("results").jsonArray
            .map { it.jsonObject }.filter { it.str("session") == sid }

    private suspend fun deviceHr(g: Graph, since: Instant): List<JsonObject> {
        val category = kvGet(g.db, HrSink.KV_CATEGORY) ?: error("no heart-rate category")
        return g.rest(
            "/api/v2/measurement/", "category" to category, "source" to "device",
            "date__gte" to since.toString(), "limit" to 1000,
        ).jsonObject.getValue("results").jsonArray.map { it.jsonObject }
    }

    private fun JsonObject.extra(key: String): String? =
        (this["extra_data"] as? JsonObject)?.get(key)?.takeUnless { it is JsonNull }?.jsonPrimitive?.content

    private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.toDoubleOrNull()

    // ------------------------------------------------------------------------------------- sign-in

    @Test
    fun signInDeviceGrantOrTestToken() = e2e { user ->
        val g = E2eArgs.graph(scope, user).also { graph = it }
        runCatching { g.tokenManager.load() }
        if (g.signedIn) g.signOut() // a fresh start: the previous run's account data goes too
        E2eArgs.context.deleteDatabase(E2eArgs.dbName(user))
        val tokens = if (E2eArgs.deviceGrant) {
            val dc = g.oidc.deviceStart()
            Host.ask("approve", user, dc.userCode)
            g.oidc.deviceAwait(dc)
        } else {
            val access = E2eArgs.accessToken ?: error("needs deviceGrant=true or testAccessToken")
            Tokens(access, E2eArgs.refreshToken ?: "unused", Instant.now().plusSeconds(3000), Oidc.SCOPES)
        }
        g.signedIn(tokens)
        assertEquals(AuthState.SignedIn, g.tokenManager.state.value)
        sync(g)
        val seed = Host.seed(user)
        assertEquals("the seeded routine is today's", seed.long("routine"), g.todayReader.currentRoutineId())
        homeShows(g, seed.str("label"))
        log("signed in $user (deviceGrant=${E2eArgs.deviceGrant}); home shows ${seed.str("label")}")
    }

    // ------------------------------------------------------------------------------ strength day

    /** W1: a weight above the published max_weight is logged like any other; nothing warns. */
    @Test
    fun aWeightAbovePublishedMaxWeightLogsWithoutWarning() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val seed = Host.seed(user)
        val a = open(g)
        until("the first set") { a.vm.state.value is SessionState.Set }
        val set = a.vm.state.value as SessionState.Set
        // the cap as wger serves it for this slot entry (max-weight-config), not as the watch parsed it
        val plan = g.rest("/api/v2/routine/${seed.long("routine")}/date-sequence-gym/").jsonArray
            .map { it.jsonObject }.first { it.str("date") == today().toString() }
        val served = plan.getValue("slots").jsonArray.flatMap { it.jsonObject.getValue("sets").jsonArray }
            .map { it.jsonObject }.first { it.long("slot_entry_id") == set.step.entry.slotEntryId }
        val cap = served.num("max_weight") ?: error("no max_weight published for ${set.step.entry.slotEntryId}")
        assertEquals("the watch reads the published cap", cap, set.step.entry.target.maxWeight!!, 1e-9)
        assertTrue("the planned load is under the cap", set.weight!! <= cap)
        while ((a.vm.state.value as SessionState.Set).weight!! <= cap) a.vm.adjust(a.vm.shownPage(), Field.WEIGHT, 1)
        val over = (a.vm.state.value as SessionState.Set).weight!!
        a.vm.logSet(a.vm.shownPage())
        until("rest") { a.vm.state.value is SessionState.Rest }
        val logs = g.gymStore.sessionLogs(a.vm.sessionId!!).first()
        assertEquals("exactly one log, written at once", 1, logs.size)
        assertEquals("the weight as entered, one step over the cap", over, logs.single().weight!!, 1e-9)
        Host.put("cap-session", a.vm.sessionId!!) // strengthSessionLogsAllSetsWithTargets asserts it never joins this session
        a.vm.finish() // the session must be ended, or the next method joins it
        until("finished") { a.vm.state.value is SessionState.Finished }
        log("cap $cap: $over logged at once")
    }

    @Test
    fun strengthSessionLogsAllSetsWithTargets() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val seed = Host.seed(user)
        val start = Instant.now()
        val a = open(g)
        until("the first set") { a.vm.state.value is SessionState.Set }
        val sid = a.vm.sessionId!!
        Host.get("cap-session")?.let { assertNotEquals("the cap test's ended session is never joined", it, sid) }
        val day = a.vm.day!!
        logSets(a, null, holdMs = 7_000) // about 9 x 8 s of synthetic heart rate
        assertTrue("all done: ${a.vm.state.value}", a.vm.state.value is SessionState.AllDone)
        a.vm.finish()
        until("finished") { a.vm.state.value is SessionState.Finished }
        drained(g)
        val logs = sessionLogs(g, sid)
        val planned = day.entries.sumOf { it.sets }
        assertEquals("every planned set reached wger", planned, logs.size)
        for (l in logs) {
            assertTrue("tagged ${l.str("id")}", isWatchTagged(l.str("id")))
            assertEquals(seed.long("routine"), l.long("routine"))
            assertEquals(day.iteration.toLong(), l.long("iteration"))
            val entry = day.entries.first { it.slotEntryId == l.long("slot_entry") }
            assertEquals(entry.exerciseId, l.long("exercise"))
            assertEquals(entry.target.repsUnit?.toLong(), l["repetitions_unit"]?.jsonPrimitive?.longOrNull)
            assertEquals(entry.target.reps, l.num("repetitions_target"))
            assertEquals(entry.target.reps, l.num("repetitions"))
            assertEquals(entry.target.weightUnit?.toLong(), l["weight_unit"]?.jsonPrimitive?.longOrNull)
            assertEquals(entry.target.weight, l.num("weight_target"))
            assertEquals(entry.target.rir, l.num("rir_target"))
        }
        val s = g.rest("/api/v2/workoutsession/$sid/").jsonObject
        assertEquals("the session's day is the seeded day", seed.long("day"), s.long("day"))
        assertEquals(seed.long("routine"), s.long("routine"))
        val again = open(g)
        until("the finished day reopens read-only") { again.vm.state.value == SessionState.DoneToday }
        Host.put("strength-session", sid)
        Host.put("strength-start", start.toString())
        log("strength session $sid: ${logs.size} logs")
    }

    @Test
    fun workoutHrLandsInWgerAsDeviceMeasurements() = e2e { user ->
        val g = signedIn(user)
        val sid = Host.get("strength-session") ?: error("run strengthSessionLogsAllSetsWithTargets first")
        val since = Instant.parse(Host.get("strength-start")!!).minusSeconds(60)
        val rows = deviceHr(g, since).filter { it.extra("session") == sid }
        assertTrue("device HR rows for the session: ${rows.size}", rows.size >= 10)
        assertTrue(rows.all { it.extra("kind") == "workout" && it.str("source") == "device" })
        val times = rows.map { OffsetDateTime.parse(it.str("date")).toInstant() }.sorted()
        assertTrue("5 s buckets", times.all { it.toEpochMilli() % 5_000 == 0L })
        assertEquals("one row per bucket", times.size, times.distinct().size)
        val span = Duration.between(times.first(), times.last()).seconds
        assertTrue("dense: ${times.size} rows over $span s", times.size >= (span / 5 + 1) * 8 / 10)
        Host.put("strength-hr", rows.size.toString())
        log("session $sid: ${rows.size} device HR rows over $span s")
    }

    // ------------------------------------------------------------------------------ republish

    @Test
    fun republishMidWeekSwitchesRoutine() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val before = g.todayReader.currentRoutineId()
        assertEquals(Host.seed(user).long("routine"), before)
        Host.ask("republish", user, timeoutMs = 300_000)
        val seed = Host.seed(user)
        assertNotEquals("a new routine", before, seed.long("routine"))
        syncUntilRoutine(g, seed.long("routine"))
        assertEquals("the watch follows the newer routine", seed.long("routine"), g.todayReader.currentRoutineId())
        val view = g.todayReader.read()
        val day = (view.today as? Today.Workout)?.day ?: error("today: ${view.today}")
        assertEquals(seed.long("day"), day.dayId)
        assertTrue("nothing done on the new routine yet", !view.done)
        homeShows(g, seed.str("label"))
        log("routine $before -> ${seed.long("routine")}")
    }

    @Test
    fun switchToPhoneAndBack() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val seed = Host.seed(user)
        val a = open(g)
        until("the first set") { a.vm.state.value is SessionState.Set }
        val sid = a.vm.sessionId!!
        val day = a.vm.day!!
        assertEquals("on the republished routine", seed.long("routine"), day.routineId)
        logSets(a, 2)
        until("the third set") { a.vm.state.value is SessionState.Set }
        drained(g, "the session and two sets to upload")
        val t0 = System.nanoTime() // from the request: phone_sim's uploads and the bridge are included
        Host.ask("phone_sets", sid, "2")
        // the fifth set in plan order
        val order = day.entries.flatMap { e -> (1..e.sets).map { e.slotEntryId to it } }
        val (entry5, set5) = order[4]
        until("the watch to follow the phone's two sets", 30_000) {
            (a.vm.state.value as? SessionState.Set)?.step?.let { it.entry.slotEntryId == entry5 && it.setIndex == set5 } == true
        }
        val followedS = (System.nanoTime() - t0) / 1e9
        // back on the watch: the rest of the sets, then Finish (ruling T13-session: the phone's end comes
        // only after this; an ended session is never logged into again)
        logSets(a, null)
        a.vm.finish()
        until("finished") { a.vm.state.value is SessionState.Finished }
        drained(g)
        val watchEnd = g.gymStore.sessionTimes(sid).second!!
        Host.ask("phone_end", sid) // Flutter's end-of-workout form saves the same session
        until("the phone's end to arrive", 60_000) { g.gymStore.sessionTimes(sid).second?.isAfter(watchEnd) == true }
        assertEquals("an ended session is never offered for new logging", null, g.gymStore.reusableSession(day.routineId))
        val again = open(g)
        until("a finished day reopens read-only") { again.vm.state.value == SessionState.DoneToday }
        val sessions = g.rest("/api/v2/workoutsession/", "routine" to day.routineId, "limit" to 100)
            .jsonObject.getValue("results").jsonArray.map { it.jsonObject }
        assertEquals("one session in wger", listOf(sid), sessions.map { it.str("id") })
        val logs = sessionLogs(g, sid)
        assertEquals(order.size, logs.size)
        val tagged = logs.count { isWatchTagged(it.str("id")) }
        assertEquals("7 watch logs, 2 phone logs", order.size - 2, tagged)
        Host.put("switch-session", sid)
        log("switch: followed the phone ${"%.1f".format(followedS)} s after asking for its 2 sets; logs ${logs.size} (tagged $tagged)")
    }

    // ------------------------------------------------------------------------------ stale cache

    @Test
    fun staleCacheShowsMayHaveChanged() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val rid = g.todayReader.currentRoutineId()!!
        assertTrue("fresh after the sync", (g.todayReader.read().today as Today.Workout).stale.not())
        try {
            shell("cmd connectivity airplane-mode enable")
            until("offline", 20_000) { runCatching { g.routineCache.refresh(rid) }.isFailure }
            val later = TodayReader(g.db, g.routineCache, Clock.offset(Clock.systemDefaultZone(), Duration.ofMinutes(61))) { zone }
            val view = later.read()
            val w = view.today as? Today.Workout ?: error("today: ${view.today}")
            assertTrue("61 min later the cached plan is stale", w.stale)
            val ui = homeUi(AuthState.SignedIn, view, 0, true)
            homeShows(object : HomeSource { override val home: Flow<HomeUi> = flowOf(ui) }, "may have changed")
        } finally {
            shell("cmd connectivity airplane-mode disable")
        }
        until("online", 30_000) { runCatching { g.routineCache.refresh(rid) }.isSuccess }
    }

    // ------------------------------------------------------------------------------ talk test

    @Test
    fun recordHrForTalkTest() = e2e { user ->
        val g = signedIn(user)
        grantSessionPermissions(E2eArgs.context)
        g.hrSink.ensureCategory()
        val r = (g.recorder.open() as? RecordOpen.Opened)?.recording ?: error("recording did not open")
        until("recording") { r.vm.state.value is RecordState.Recording }
        val start = Instant.now()
        delay(120_000)
        r.vm.stop()
        val end = Instant.now()
        until("hr_buffer drained", 60_000) {
            g.db.get("SELECT count(*) AS n FROM hr_buffer WHERE status = 'pending'") { it.getLong("n") } == 0L
        }
        val rows = deviceHr(g, start.minusSeconds(30)).filter { it.extra("kind") == "talk_test" && it.extra("session") == null }
        assertTrue("at least 110 talk_test rows for 2 minutes: ${rows.size}", rows.size >= 110)
        Host.put("talk", "$start $end ${rows.size}")
        log("talk test $start..$end: ${rows.size} rows")
    }

    @Test
    fun watchDbSize() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val f = E2eArgs.context.getDatabasePath(E2eArgs.dbName(user))
        val bytes = listOf(f, java.io.File(f.path + "-wal")).filter { it.exists() }.sumOf { it.length() }
        assertTrue("watch database $bytes bytes <= 50 MB", bytes <= 50L * 1024 * 1024)
        Host.put("db-bytes", bytes.toString())
        log("watch database: $bytes bytes")
    }

    // ------------------------------------------------------------------------------ stock server

    @Test
    fun hrSinkRefusedOnStockServer() = e2e { user ->
        val g = signedIn(user)
        val seed = Host.seed(user)
        syncUntilRoutine(g, seed.long("routine")) // republished after the switch to stock
        val a = open(g)
        until("the first set") { a.vm.state.value is SessionState.Set }
        val sid = a.vm.sessionId!!
        logSets(a, 2, holdMs = 10_000)
        a.vm.finish()
        until("finished") { a.vm.state.value is SessionState.Finished }
        until("HR answered by the server", 120_000) {
            g.db.get("SELECT count(*) AS n FROM hr_buffer WHERE status = 'pending'") { it.getLong("n") } == 0L
        }
        val refused = g.db.get("SELECT count(*) AS n FROM hr_buffer WHERE status = 'refused' AND session_id = ?", listOf(sid)) { it.getLong("n") }
        assertTrue("this session's HR rows are parked: $refused", refused > 0)
        val counter = kvGet(g.db, HrSink.KV_REFUSED)?.toLong() ?: 0
        assertTrue("hr_refused = $counter", counter > 0)
        assertEquals(HomeUi.HR_REFUSED, g.home.first { it.footer != null }.footer)
        homeShows(g, HomeUi.HR_REFUSED)
        drained(g, "the PowerSync queue to drain despite the refused HR")
        assertEquals("the session's logs are uploaded", 2, sessionLogs(g, sid).size)
        Host.put("stock-session", sid)
        log("stock: $refused HR rows parked (hr_refused=$counter); 2 logs uploaded")
    }

    // ------------------------------------------------------------------------------ watchtest2

    @Test
    fun zone2DayTimedWithSyntheticHr() = e2e { user ->
        val g = signedIn(user)
        sync(g)
        val seed = Host.seed(user)
        val start = Instant.now()
        val a = open(g)
        until("timed") { a.vm.state.value is SessionState.Timed }
        val timed = a.vm.state.value as SessionState.Timed
        assertEquals(3, timed.plannedMinutes)
        val sid = a.vm.sessionId!!
        delay(3 * 60_000L + 10_000)
        a.vm.finish()
        until("finished") { a.vm.state.value is SessionState.Finished }
        drained(g)
        val logs = sessionLogs(g, sid)
        assertEquals("one minutes log", 1, logs.size)
        assertEquals(3.0, logs.single().num("repetitions")!!, 1e-9)
        assertEquals(4L, logs.single().long("repetitions_unit"))
        assertEquals(seed.long("day"), g.rest("/api/v2/workoutsession/$sid/").jsonObject.long("day"))
        until("HR uploaded", 60_000) {
            g.db.get("SELECT count(*) AS n FROM hr_buffer WHERE status = 'pending'") { it.getLong("n") } == 0L
        }
        val hr = deviceHr(g, start.minusSeconds(30)).count { it.extra("session") == sid }
        assertTrue("device HR for the timed session: $hr", hr >= 30)
        Host.put("zone2-session", sid)
        log("zone 2: session $sid, 1 log of 3 min, $hr HR rows")
    }
}
