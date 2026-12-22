package io.github.barkerd427.wgerwear.session

import android.content.Context
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.ExerciseTrackedStatus
import androidx.health.services.client.getCurrentExerciseInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.powersync.db.getLong
import com.powersync.db.getString
import com.powersync.db.getStringOptional
import io.github.barkerd427.wgerwear.BuildConfig
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.sync.kvGet
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Health Services synthetic heart rate end to end through the app's own path (run by
 * `scripts/emulator-tests.sh`, which enables the synthetic providers, starts synthetic running, signs
 * `watchtest` in on the local wger stack with the `device` source and passes the token as
 * `testAccessToken`; skipped without it).
 *
 * A separate [Graph] signed in with that token; `SessionController.open()` -> the view model starts a
 * 60 s STRENGTH session -> `HealthServicesHrSource` -> `SessionHr` -> `HrSink`. During it `hr_buffer`
 * gains one row per closed 5 s bucket (at least 10), each with an `external_id` and this session's id;
 * `finish()` ends the exercise, flushes and records: wger then has device measurements for 12 ± 2
 * buckets of this session, which are exactly the buffered `external_id`s plus at most the flushed one,
 * `hr_buffer` is empty and no exercise of ours is left running.
 */
@RunWith(AndroidJUnit4::class)
class SyntheticHrTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "synthetic-hr-test.db"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var g: Graph

    @After
    fun tearDown() {
        if (::g.isInitialized) runBlocking {
            // Local sign-out only: the access token is the host's shared test grant, and Graph.signOut
            // revokes it since W-10, which broke the next class that uses it (e2e 20261026-181942).
            runCatching { g.resetSignIn() }
            g.db.close()
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private data class Buffered(val externalId: String, val t: Long, val session: String?)

    private suspend fun buffered() = g.db.getAll("SELECT external_id, t, session_id FROM hr_buffer ORDER BY t") {
        Buffered(it.getString("external_id"), it.getLong("t"), it.getStringOptional("session_id"))
    }

    @Test
    fun sixtySecondStrengthSessionThroughTheController() = runBlocking<Unit> {
        val token = InstrumentationRegistry.getArguments().getString("testAccessToken")
        assumeTrue("needs scripts/emulator-tests.sh (local wger stack + synthetic HR)", !token.isNullOrEmpty())
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(context, scope, storeName = "synthetic-hr-test-tokens", dbFilename = dbName, sessionConnect = false)
        // The test token has no usable refresh token; it is valid for the test's few minutes.
        g.tokenManager.signIn(Tokens(token!!, "unused", Instant.now().plusSeconds(3000), Oidc.SCOPES)) { clearAccountData(g.db) }
        seedStrengthToday(g)
        g.hrSink.ensureCategory()

        val a = (g.sessions.open() as OpenResult.Opened).session
        until("set screen") { a.vm.state.value is SessionState.Set }
        val sessionId = a.vm.sessionId!!
        val start = Instant.now()
        delay(60_000)
        val during = buffered()
        assertTrue("at least 10 closed buckets during the session, got ${during.size}", during.size >= 10)
        assertTrue(during.all { it.externalId.isNotEmpty() && it.session == sessionId })
        assertTrue("one row per bucket", during.map { it.t }.distinct().size == during.size && during.all { it.t % 5_000 == 0L })

        a.vm.finish() // stop the exercise -> flush -> record
        assertEquals("hr_buffer is empty after the upload", 0, buffered().size)
        val status = HealthServices.getClient(context).exerciseClient.getCurrentExerciseInfo().exerciseTrackedStatus
        assertTrue("our exercise ended (status $status)", status != ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS)

        val category = kvGet(g.db, HrSink.KV_CATEGORY)!!
        val res = g.http.get("${BuildConfig.WGER_BASE_URL}/api/v2/measurement/") {
            bearerAuth(token)
            parameter("category", category)
            parameter("source", "device")
            parameter("date__gte", start.minusSeconds(30).toString())
            parameter("limit", 500)
        }
        val mine = Json.parseToJsonElement(res.bodyAsText()).jsonObject.getValue("results").jsonArray
            .map { it.jsonObject }
            .filter { (it["extra_data"] as? JsonObject)?.get("session")?.jsonPrimitive?.content == sessionId }
            .map { it.getValue("external_id").jsonPrimitive.content }.toSet()
        val before = during.map { it.externalId }.toSet()
        assertTrue("every buffered bucket reached wger", mine.containsAll(before))
        assertTrue("at most the flushed bucket more: ${mine.size} vs ${before.size}", mine.size - before.size in 0..2)
        assertTrue("12 ± 2 five-second buckets: ${mine.size}", mine.size in 10..14)
        Log.i("SyntheticHrTest", "buffered=${during.size} wger=${mine.size} status=$status")
    }
}
