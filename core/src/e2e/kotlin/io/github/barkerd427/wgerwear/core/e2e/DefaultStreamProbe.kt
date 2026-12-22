package io.github.barkerd427.wgerwear.core.e2e

import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.getLong
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import com.powersync.inMemory
import com.powersync.sync.SyncOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.File
import java.net.URI
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Task 13 `deviceHrNotOnDefaultStream`: connects a PowerSync client the way a PHONE does (the default,
 * auto-subscribed streams only; no `watch_gym`) as one user of the LOCAL wger stack and prints how many
 * `measurements_measurement` rows it received with `source = 'device'` (must be 0: the sync rules keep
 * device heart rate off phones) and how many others (must be > 0, so the 0 is not vacuous).
 *
 *     ./gradlew :core:defaultStreamProbe --args="--user watchtest --token-file FILE [--base-url URL]"
 *
 * FILE holds an access token for that user (family-assistant scripts/watch-e2e/approve_device.py
 * --token-for); it is never printed. Exit 0 only when device = 0 and other > 0.
 */
fun main(args: Array<String>) {
    if (args.size % 2 != 0 || args.toList().chunked(2).any { !it[0].startsWith("--") }) usage()
    val opts = args.toList().chunked(2).associate { (k, v) -> k.removePrefix("--") to v }
    val user = opts["user"] ?: usage()
    val tokenFile = opts["token-file"] ?: usage()
    val base = (opts["base-url"] ?: "http://localhost:8000").trimEnd('/')
    require(URI(base).host in setOf("localhost", "127.0.0.1")) { "refusing non-local wger $base" }
    val token = File(tokenFile).readText().trim()
    val http = HttpClient(OkHttp)
    val schema = Schema(
        Table(
            "measurements_measurement",
            listOf(
                Column.text("category_id"), Column.text("date"), Column.text("value"), Column.text("notes"),
                Column.text("source"), Column.text("external_id"), Column.text("extra_data"),
            ),
        ),
    )
    val connector = object : PowerSyncBackendConnector() {
        override suspend fun fetchCredentials(): PowerSyncCredentials {
            val res = http.get("$base/api/v2/powersync-token") { bearerAuth(token) }
            check(res.status.isSuccess()) { "powersync-token: HTTP ${res.status.value}" }
            val body = Json.parseToJsonElement(res.bodyAsText()).jsonObject
            // emulator mode: the server names itself 10.0.2.2, which is localhost from here
            val endpoint = body.getValue("powersync_url").jsonPrimitive.content.replace("10.0.2.2", "localhost")
            return PowerSyncCredentials(endpoint = endpoint, token = body.getValue("token").jsonPrimitive.content)
        }

        override suspend fun uploadData(database: PowerSyncDatabase) {} // read-only
    }
    val (device, other) = runBlocking {
        val db = PowerSyncDatabase.inMemory(schema, this)
        try {
            db.connect(connector, options = SyncOptions(includeDefaultStreams = true))
            withTimeout(180_000) { db.waitForFirstSync() }
            val device = db.get("SELECT count(*) AS n FROM measurements_measurement WHERE source = 'device'") { it.getLong("n") }
            val other = db.get("SELECT count(*) AS n FROM measurements_measurement WHERE source <> 'device'") { it.getLong("n") }
            device to other
        } finally {
            db.disconnect()
            db.close()
            http.close()
        }
    }
    println("defaultStreamProbe user=$user default streams: device_rows=$device other_measurement_rows=$other")
    exitProcess(if (device == 0L && other > 0L) 0 else 1)
}

private fun usage(): Nothing {
    System.err.println("usage: --user USER --token-file FILE [--base-url http://localhost:8000]")
    exitProcess(2)
}
