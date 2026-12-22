package io.github.barkerd427.wgerwear.work

import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.github.barkerd427.wgerwear.session.OpenResult
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.seedStrengthToday
import io.github.barkerd427.wgerwear.session.until
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The worker's run against the app's own graph: it never opens a second connection beside a session's. */
@RunWith(AndroidJUnit4::class)
class SyncRunTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dbName = "sync-run-test.db"
    private lateinit var g: Graph

    @After
    fun tearDown() {
        runBlocking {
            if (::g.isInitialized) {
                clearAccountData(g.db)
                g.db.close()
            }
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    @Test
    fun aRunDuringASessionUsesTheSessionsConnection() = runBlocking<Unit> {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(
            context, scope, storeName = "sync-run-test-tokens", dbFilename = dbName, sessionConnect = true,
            elapsedClock = ElapsedClock { SystemClock.elapsedRealtime() },
        )
        val connects = AtomicInteger()
        g.connectSync = { connects.incrementAndGet() }
        g.tokenManager.load()
        runCatching { g.tokenManager.signOut() }
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "sync-run")) {}
        seedStrengthToday(g)

        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("the session connected") { connects.get() == 1 }

        SyncWorker.syncRun(g)
        assertEquals("the run reused the session's connection", 1, connects.get())

        // The account changes under the session: it ends and lets go of the connection.
        g.accountGate.switching { end -> end() }
        until("session ended") { a.vm.state.value == SessionState.Ended }
        SyncWorker.syncRun(g)
        assertEquals("with no session the run connects itself", 2, connects.get())
    }

    /**
     * The session holds the connection. This test's database never synced, so no checkpoint will arrive. A run
     * on it must not wait out its 60 s budget holding the sync lock (the end screen stayed on "Syncing..."
     * for minutes).
     */
    @Test
    fun aRunOnTheSessionsConnectionDoesNotWaitForACheckpointAndFreesTheLock() = runBlocking<Unit> {
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(
            context, scope, storeName = "sync-run-test-tokens", dbFilename = dbName, sessionConnect = true,
            elapsedClock = ElapsedClock { SystemClock.elapsedRealtime() },
        )
        val connects = AtomicInteger()
        g.connectSync = { connects.incrementAndGet() }
        g.tokenManager.load()
        runCatching { g.tokenManager.signOut() }
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "sync-run")) {}
        seedStrengthToday(g)
        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        until("the session connected") { connects.get() == 1 }

        // Caught up: the connection has uploaded what the session wrote (the stubbed connect uploads nothing,
        // and the run rightly waits for a queued upload to leave, so complete the entries as a connection would).
        while (true) (g.db.getCrudBatch() ?: break).complete(null)

        val began = SystemClock.elapsedRealtime()
        SyncWorker.syncRun(g)
        val tookMs = SystemClock.elapsedRealtime() - began
        assertTrue("the run took ${tookMs} ms; it must not wait for a checkpoint", tookMs < 10_000)
        assertTrue("the sync lock is free", g.syncLock.tryLock().also { if (it) g.syncLock.unlock() })
    }
}
