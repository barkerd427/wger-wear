package io.github.barkerd427.wgerwear.record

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
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.sync.kvGet
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.until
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
import kotlinx.serialization.json.JsonNull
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
 * The talk-test recording end to end with Health Services synthetic heart rate (run by
 * `scripts/emulator-tests.sh` with the local wger stack; skipped without its token): the recorder's
 * WALK exercise for 60 s stores one `hr_buffer` row per second as samples arrive (`talk_test`, no
 * session, each with an `external_id`); Stop ends the exercise, flushes and records, and wger then has
 * at least 55 `talk_test` device rows for that minute, exactly the buffered `external_id`s plus at most
 * the flushed one, with `extra_data.session` null.
 */
@RunWith(AndroidJUnit4::class)
class SyntheticTalkTestTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "synthetic-talk-test.db"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var g: Graph

    @After
    fun tearDown() {
        if (::g.isInitialized) runBlocking {
            runCatching { g.recorder.active.value?.vm?.stop() }
            // Local sign-out only: the access token is the host's shared test grant, and Graph.signOut
            // revokes it since W-10, which broke the next class that uses it (e2e 20261026-181942).
            runCatching { g.resetSignIn() }
            g.db.close()
        }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    private data class Buffered(val externalId: String, val t: Long, val session: String?, val kind: String)

    private suspend fun buffered() = g.db.getAll("SELECT external_id, t, session_id, kind FROM hr_buffer ORDER BY t") {
        Buffered(it.getString("external_id"), it.getLong("t"), it.getStringOptional("session_id"), it.getString("kind"))
    }

    @Test
    fun sixtySecondTalkTestRecording() = runBlocking<Unit> {
        val token = InstrumentationRegistry.getArguments().getString("testAccessToken")
        assumeTrue("needs scripts/emulator-tests.sh (local wger stack + synthetic HR)", !token.isNullOrEmpty())
        grantSessionPermissions(context)
        context.deleteDatabase(dbName)
        g = Graph(context, scope, storeName = "synthetic-talk-test-tokens", dbFilename = dbName, sessionConnect = false)
        g.tokenManager.signIn(Tokens(token!!, "unused", Instant.now().plusSeconds(3000), Oidc.SCOPES)) { clearAccountData(g.db) }
        g.hrSink.ensureCategory()

        val r = (g.recorder.open() as RecordOpen.Opened).recording
        until("recording") { r.vm.state.value is RecordState.Recording }
        assertTrue("heart rate on", r.hrOn.value)
        val start = Instant.now()
        delay(60_000)
        val during = buffered()
        assertTrue("dense: at least 55 rows in 60 s, got ${during.size}", during.size >= 55)
        assertTrue(during.all { it.externalId.isNotEmpty() && it.session == null && it.kind == "talk_test" })
        assertEquals("one row per second", during.size, during.map { it.t }.distinct().size)
        assertTrue("whole seconds", during.all { it.t % 1_000 == 0L })

        r.vm.stop() // ends the exercise -> flush -> record
        assertEquals(RecordState.Stopped(r.copy.talkSafety), r.vm.state.value)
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
        val rows = Json.parseToJsonElement(res.bodyAsText()).jsonObject.getValue("results").jsonArray.map { it.jsonObject }
            .filter { (it["extra_data"] as? JsonObject)?.get("kind")?.jsonPrimitive?.content == "talk_test" }
        assertTrue("no session on talk-test rows", rows.all { (it["extra_data"] as JsonObject)["session"] == JsonNull })
        val mine = rows.map { it.getValue("external_id").jsonPrimitive.content }.toSet()
        val before = during.map { it.externalId }.toSet()
        assertTrue("every buffered second reached wger", mine.containsAll(before))
        assertTrue("at least 55 per minute in wger: ${mine.size}", mine.size >= 55)
        Log.i("SyntheticTalkTestTest", "buffered=${during.size} wger=${mine.size} status=$status")
    }
}
