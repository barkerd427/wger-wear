package io.github.barkerd427.wgerwear.e2e

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barkerd427.wgerwear.BuildConfig
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.session.shell
import io.github.barkerd427.wgerwear.session.until
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Instrumentation arguments of the local e2e suite (`scripts/emulator-tests.sh`, driven by
 * family-assistant `scripts/watch-e2e/run.sh`), read from the environment by `watch/build.gradle.kts`
 * so no token ever appears on a command line:
 *
 * - `testUser` (WGER_E2E_USER): the local test user; without it every [WatchE2eTest] is skipped.
 * - `wgerBaseUrl` (WGER_E2E_BASE_URL): must equal the build's `WGER_BASE_URL` (the app has one server).
 * - `testAccessToken` / `testRefreshToken` (WGER_TEST_ACCESS_TOKEN / WGER_TEST_REFRESH_TOKEN): a grant
 *   made on the host for this watch, or `deviceGrant=true` (WGER_E2E_DEVICE_GRANT): the test runs the
 *   app's own device flow and the host approves the code ([Host.ask] `approve`).
 */
object E2eArgs {
    private val args get() = InstrumentationRegistry.getArguments()
    val user: String? get() = args.getString("testUser")?.takeIf { it.isNotBlank() }
    val baseUrl: String get() = args.getString("wgerBaseUrl") ?: BuildConfig.WGER_BASE_URL
    val accessToken: String? get() = args.getString("testAccessToken")?.takeIf { it.isNotBlank() }
    val refreshToken: String? get() = args.getString("testRefreshToken")?.takeIf { it.isNotBlank() }
    val deviceGrant: Boolean get() = args.getString("deviceGrant") == "true"

    val context: Context get() = ApplicationProvider.getApplicationContext()

    /** One database and token store per test user; they persist across instrumentation runs (the APKs stay installed). */
    fun dbName(user: String) = "e2e-$user.db"
    fun storeName(user: String) = "e2e-$user-tokens"

    fun graph(scope: CoroutineScope, user: String): Graph =
        Graph(context, scope, storeName = storeName(user), dbFilename = dbName(user), sessionConnect = true)
            .also { it.requestTileUpdate = {} } // the tile belongs to the app's own graph
}

/**
 * The host side of the suite. The host writes into `/data/local/tmp/wger-e2e/` (seed files, acks), which
 * the test reads through the shell (UiAutomation); the test writes requests and results into its own
 * `files/e2e/`, which the host reads with `run-as`. Requests are fixed action names that `run.sh` maps to
 * its own scripts (`approve`, `phone_sets`, `phone_end`, `republish`); nothing from the test is executed.
 */
object Host {
    private const val DIR = "/data/local/tmp/wger-e2e"
    private val root get() = File(E2eArgs.context.filesDir, "e2e")

    /** A file the host left for the tests, or null. */
    fun file(name: String): String? = shell("cat $DIR/$name").trim().takeIf { it.isNotEmpty() }

    /** What `seed_routine.py` printed for [user] (routine, day, label, ...). */
    fun seed(user: String): JsonObject =
        Json.parseToJsonElement(file("seed-$user.json") ?: error("no seed for $user: run.sh writes $DIR/seed-$user.json")).jsonObject

    /** A value for the host or a later test of the suite (`files/e2e/out/<name>`). */
    fun put(name: String, value: String) {
        File(root, "out").apply { mkdirs() }.resolve(name).writeText(value)
    }

    fun get(name: String): String? = File(root, "out/$name").takeIf { it.exists() }?.readText()

    /** Asks the host for [action] and waits for its answer (`ack/<request>`); an answer starting with "error" fails. */
    suspend fun ask(action: String, vararg args: String, timeoutMs: Long = 180_000): String {
        val dir = File(root, "req").apply { mkdirs() }
        val name = "${System.currentTimeMillis()}-$action"
        val tmp = File(dir, ".$name")
        tmp.writeText((listOf(action) + args).joinToString(" "))
        check(tmp.renameTo(File(dir, name)))
        var answer: String? = null
        until("the host to answer $action", timeoutMs) { file("ack/$name")?.also { answer = it } != null }
        check(!answer!!.startsWith("error")) { "host: $answer" }
        return answer!!
    }
}

/** GET on the local wger with the graph's own token; the parsed JSON. */
suspend fun Graph.rest(path: String, vararg params: Pair<String, Any>): JsonElement {
    val res = http.get("${E2eArgs.baseUrl}$path") {
        bearerAuth(tokenManager.get())
        params.forEach { (k, v) -> parameter(k, v) }
    }
    check(res.status.isSuccess()) { "GET $path: HTTP ${res.status.value}" }
    return Json.parseToJsonElement(res.bodyAsText())
}

fun JsonObject.long(key: String): Long = getValue(key).jsonPrimitive.long
fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
