package io.github.barkerd427.wgerwear.work

import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.github.barkerd427.wgerwear.session.OpenResult
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.seedStrengthToday
import io.github.barkerd427.wgerwear.session.until
import java.time.Instant
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** What opening the app asks of the sync kicker, against the app's own graph. */
@RunWith(AndroidJUnit4::class)
class AppOpenKickTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dbName = "app-open-kick-test.db"
    private val storeName = "app-open-kick-test-tokens"
    private val kicks = Collections.synchronizedList(mutableListOf<KickFrom>())
    private lateinit var g: Graph

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        runBlocking {
            if (::g.isInitialized) {
                runCatching { clearAccountData(g.db) }
                runCatching { g.db.close() }
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private fun newGraph(): Graph = Graph(
        context, scope, storeName = storeName, dbFilename = dbName,
        elapsedClock = ElapsedClock { SystemClock.elapsedRealtime() },
    ).also {
        it.kicker = SyncKicker { from -> kicks += from }
        g = it
    }

    private suspend fun signedInSeeded(): Graph {
        val graph = newGraph()
        graph.tokenManager.load()
        runCatching { graph.tokenManager.signOut() }
        graph.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "app-open")) {}
        seedStrengthToday(graph)
        // The seeded rows queue uploads as a sync would have left them done: drain, so nothing is pending.
        while (true) (graph.db.getCrudBatch() ?: break).complete(null)
        kicks.clear()
        return graph
    }

    private suspend fun makeStale() {
        g.db.execute("UPDATE routine_cache SET fetched_at = ?", listOf(Instant.now().minusSeconds(7_200).toString()))
    }

    private suspend fun queueASet() {
        g.db.execute("INSERT INTO manager_workoutlog (id, exercise_id, repetitions) VALUES (?, 73, 8)", listOf(uuid7(System.currentTimeMillis())))
    }

    @Test
    fun aStalePlanKicksOnAppOpen() = runBlocking<Unit> {
        signedInSeeded()
        makeStale()
        assertTrue(g.kickOnAppOpen())
        assertEquals(listOf(KickFrom.PLAN_STALE), kicks.toList())
    }

    @Test
    fun aQueuedSetKicksEvenWhenTodayCannotBeRead() = runBlocking<Unit> {
        signedInSeeded()
        queueASet()
        g.db.execute("UPDATE routine_cache SET fetched_at = 'x'")
        assertThrows(Exception::class.java) { runBlocking { g.todayReader.read() } }
        kicks.clear()
        assertTrue(g.kickOnAppOpen())
        assertEquals(listOf(KickFrom.APP_OPEN), kicks.toList())
    }

    @Test
    fun aTodayReadFailureMeansNoStaleKick() = runBlocking<Unit> {
        signedInSeeded()
        g.db.execute("UPDATE routine_cache SET fetched_at = 'x'")
        assertFalse(g.kickOnAppOpen())
        assertEquals(emptyList<KickFrom>(), kicks.toList())
    }

    @Test
    fun aColdStartWithAStalePlanKicksAfterTheTokensLoad() = runBlocking<Unit> {
        signedInSeeded()
        makeStale()
        g.db.close()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        newGraph()
        val result = scope.launch { assertTrue(g.kickOnAppOpen()) }
        g.tokenManager.load()
        result.join()
        assertEquals(listOf(KickFrom.PLAN_STALE), kicks.toList())
    }

    @Test
    fun aSecondStaleOpenWithinTheHourDoesNotKick() = runBlocking<Unit> {
        signedInSeeded()
        makeStale()
        assertTrue(g.kickOnAppOpen())
        assertFalse(g.kickOnAppOpen())
        assertEquals(listOf(KickFrom.PLAN_STALE), kicks.toList())
    }

    @Test
    fun pendingRowsStillKickEveryOpen() = runBlocking<Unit> {
        signedInSeeded()
        queueASet()
        assertTrue(g.kickOnAppOpen())
        assertTrue(g.kickOnAppOpen())
        assertEquals(listOf(KickFrom.APP_OPEN, KickFrom.APP_OPEN), kicks.toList())
    }

    @Test
    fun aFreshPlanDoesNotKick() = runBlocking<Unit> {
        signedInSeeded()
        assertFalse(g.kickOnAppOpen())
        assertEquals(emptyList<KickFrom>(), kicks.toList())
    }

    @Test
    fun noStaleKickDuringAWorkout() = runBlocking<Unit> {
        grantSessionPermissions(context)
        signedInSeeded()
        makeStale()
        g.connectSync = {}
        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        // The opened session queued its own rows; nothing may be pending, so only the open workout decides.
        while (true) (g.db.getCrudBatch() ?: break).complete(null)
        kicks.clear()
        assertFalse(g.kickOnAppOpen())
        assertEquals(emptyList<KickFrom>(), kicks.toList())
    }
}
