package io.github.barkerd427.wgerwear.core.auth

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.sync.CrudRejection
import io.github.barkerd427.wgerwear.core.sync.MutableClock
import io.github.barkerd427.wgerwear.core.sync.RejectedUploads
import io.github.barkerd427.wgerwear.core.sync.SyncHealth
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.SyncQueue
import io.github.barkerd427.wgerwear.core.sync.WgerConnector
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.sync.kvSet
import io.github.barkerd427.wgerwear.core.sync.wgerWatchSchema
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A different wger account signing in on the watch must never inherit the previous account's local data. */
class AccountSwitchTest {
    private val t0 = Instant.parse("2026-11-01T10:00:00Z")
    private val json = headersOf("Content-Type", "application/json")

    private class Server {
        lateinit var http: HttpClient
        val paths = mutableListOf<String>()
        val userinfoAuth = mutableListOf<String?>()
        var userinfoSub: String? = "2"
    }

    private fun tokens(n: Int, sub: String?) = Tokens("at-$n", "rt-$n", Instant.parse("2026-11-01T11:00:00Z"), Oidc.SCOPES, subject = sub)

    private fun rig(stored: Tokens?, test: suspend CoroutineScope.(PowerSyncDatabase, TokenManager, MemoryStore, Server) -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val server = Server()
        val engine = MockEngine { req ->
            server.paths += req.url.encodedPath
            when (req.url.encodedPath) {
                "/identity/o/api/userinfo" -> {
                    server.userinfoAuth += req.headers["Authorization"]
                    val sub = server.userinfoSub
                    if (sub == null) respond("""{"detail":"nope"}""", HttpStatusCode.Unauthorized, json)
                    else respond("""{"sub":"$sub","preferred_username":"u$sub"}""", HttpStatusCode.OK, json)
                }
                "/api/v2/measurement-category/" -> respond("""{"count":1,"results":[{"id":5,"metric_type":"heart_rate"}]}""", HttpStatusCode.OK, json)
                else -> respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
            }
        }
        server.http = HttpClient(engine)
        val clock = MutableClock(t0)
        val store = MemoryStore(stored)
        val tm = TokenManager(Oidc(HttpClient(engine), "http://wger.test", "wger-wear", clock), store, clock, this)
        try {
            test(db, tm, store, server)
        } finally {
            db.close()
        }
    }

    /** Previous account's unsent session + log, a pending HR row, cached plan and kv state. */
    private suspend fun PowerSyncDatabase.seedPreviousAccount() {
        execute("INSERT INTO manager_workoutsession (id, routine_id, day_id, impression) VALUES ('s1', 7, 21, '2')")
        execute("INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id) VALUES ('l1', 's1', 73, 7, 300)")
        execute("INSERT INTO hr_buffer (id, session_id, kind, t, bpm, external_id, status) VALUES ('h1', 's1', 'workout', 1, 80, 'e1', 'pending')")
        execute("INSERT INTO routine_cache (id, json, fetched_at) VALUES ('7', '[]', '2026-11-01T09:00:00Z')")
        execute("INSERT INTO exercise_names (id, name) VALUES ('73', 'Bench press')")
        kvSet(this, "hr_category", "5")
    }

    /** Runs both upload queues as the signed-in account; returns how many data uploads were sent. */
    private suspend fun uploads(db: PowerSyncDatabase, tm: TokenManager, server: Server): Int {
        server.paths.clear()
        WgerConnector(server.http, "http://wger.test", tm, onRejected = {}).uploadData(db)
        HrSink(db, server.http, "http://wger.test", tm, MutableClock(t0), enabled = true).upload()
        return server.paths.count { it == "/api/v2/upload-powersync-data" }
    }

    private suspend fun PowerSyncDatabase.count(table: String) = get("SELECT count(*) FROM $table") { it.getLong(0)!! }

    private suspend fun PowerSyncDatabase.assertCleared() {
        for (t in listOf("manager_workoutsession", "manager_workoutlog", "hr_buffer", "routine_cache", "exercise_names", "kv")) {
            assertEquals("$t not cleared", 0L, count(t))
        }
        assertNull(getCrudBatch())
    }

    @Test
    fun aSwitchClearsParkedRejections() = rig(stored = tokens(1, sub = "1")) { db, _, _, _ ->
        val rejected = RejectedUploads(db, MutableClock(t0))
        rejected.park(CrudRejection("k", "manager_workoutsession", "s1", "PUT", "{}", "e", 200))
        val health = SyncHealth(db, MutableClock(t0))
        health.failed(SyncQueue.CRUD, SyncProblem.SERVER_ERROR)
        health.failed(SyncQueue.HR, SyncProblem.UNREACHABLE)
        clearAccountData(db)
        assertEquals(0L, rejected.count())
        assertNull(health.current(SyncQueue.CRUD))
        assertNull(health.current(SyncQueue.HR))
        assertEquals(0L, db.count("kv"))
    }

    @Test
    fun differentSubjectClearsBeforeTokensAreStoredAndNothingUploads() = rig(stored = tokens(1, sub = "1")) { db, tm, store, server ->
        db.seedPreviousAccount()
        tm.signIn(tokens(2, sub = null)) {
            // Cleared first: the old pair is still the stored one while the data goes.
            assertEquals("rt-1", store.saved!!.refresh)
            clearAccountData(db)
        }
        assertEquals(listOf("Bearer at-2"), server.userinfoAuth)
        assertEquals("2", store.saved!!.subject)
        assertEquals("rt-2", store.saved!!.refresh)
        db.assertCleared()
        assertEquals(0, uploads(db, tm, server))
    }

    @Test
    fun sameSubjectKeepsEverything() = rig(stored = tokens(1, sub = "2").copy(needsSignIn = true)) { db, tm, store, server ->
        db.seedPreviousAccount()
        var cleared = false
        tm.signIn(tokens(2, sub = null)) { cleared = true }
        assertFalse(cleared)
        assertEquals(1L, db.count("hr_buffer"))
        assertEquals(2, db.getCrudBatch()!!.crud.size)
        assertEquals(1L, db.count("routine_cache"))
        assertEquals("2", store.saved!!.subject)
        assertEquals(2, uploads(db, tm, server)) // the same account's rows do go up
        assertFalse(store.saved!!.needsSignIn)
    }

    @Test
    fun unknownPreviousSubjectWithPendingRowsClears() = rig(stored = tokens(1, sub = null)) { db, tm, _, server ->
        db.seedPreviousAccount()
        tm.signIn(tokens(2, sub = "2")) { clearAccountData(db) }
        db.assertCleared()
        assertEquals(0, uploads(db, tm, server))
    }

    @Test
    fun signedOutWithLeftoverRowsClears() = rig(stored = null) { db, tm, _, _ ->
        // E.g. the process died between sign-out's token wipe and its database clear.
        db.seedPreviousAccount()
        tm.signIn(tokens(2, sub = "2")) { clearAccountData(db) }
        db.assertCleared()
    }

    @Test
    fun unknownNewSubjectRefusesSignInAndKeepsData() = rig(stored = tokens(1, sub = "1")) { db, tm, store, server ->
        db.seedPreviousAccount()
        server.userinfoSub = null
        var cleared = false
        try {
            tm.signIn(tokens(2, sub = null)) { cleared = true }
            fail("expected the sign-in to fail without a subject")
        } catch (_: OidcRefused) {
        }
        assertFalse(cleared)
        assertEquals("rt-1", store.saved!!.refresh)
        assertEquals(1L, db.count("hr_buffer"))
        assertTrue(db.getCrudBatch() != null)
    }
}
