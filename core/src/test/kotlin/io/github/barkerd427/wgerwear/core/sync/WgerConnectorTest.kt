package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.barkerd427.wgerwear.core.uuid.uuid7
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.entry
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Runs a real (in-memory, native) PowerSync database on the JVM; the wger server is a Ktor MockEngine. */
class WgerConnectorTest {
    private val json = headersOf("Content-Type", "application/json")
    private val day = DayPlan(7, 21, 2, LocalDate.parse("2026-10-20"), "Push", false, "", listOf(entry(id = 300, exerciseId = 73)))

    private suspend fun PowerSyncDatabase.queueSession() =
        GymStore(this, Clock.systemUTC(), ZoneId.of("America/New_York")).startOrJoin(day, Instant.parse("2026-10-20T17:00:00Z"))

    @Test
    fun offlineWritesQueueAndUploadInWgerShape() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val start = Instant.parse("2026-10-20T17:00:00Z")
        val store = GymStore(db, Clock.systemUTC(), ZoneId.of("America/New_York"))
        val session = store.startOrJoin(day, start)
        store.logSet(session, day, day.entries.single(), reps = 8.0, repsUnit = 1, weight = 60.0, weightUnit = 1,
            rir = 2.0, at = start.plusSeconds(300))
        store.finish(session, start.plusSeconds(3600))

        val sent = mutableListOf<Pair<HttpMethod, String>>()
        val engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/api/v2/upload-powersync-data" -> {
                    assertEquals("Bearer at-123", req.headers["Authorization"])
                    sent += req.method to (req.body as TextContent).text
                    respond("""{"id":"x"}""", HttpStatusCode.OK, json)
                }
                else -> error("unexpected ${req.url}")
            }
        }
        val connector = WgerConnector(HttpClient(engine), "https://wger.example", FakeTokens("at-123"), onRejected = {})
        // Each execute() is its own transaction: session insert, log insert, session update
        repeat(3) { connector.uploadData(db) }

        assertEquals(listOf(HttpMethod.Put, HttpMethod.Put, HttpMethod.Patch), sent.map { it.first })
        val log = Json.parseToJsonElement(sent[1].second).jsonObject
        assertEquals("manager_workoutlog", log["table"]!!.jsonPrimitive.content)
        val data = log["data"]!!.jsonObject
        assertEquals(session, data["session"]!!.jsonPrimitive.content) // session_id -> session
        assertEquals("73", data["exercise"]!!.jsonPrimitive.content)
        assertEquals("300", data["slot_entry"]!!.jsonPrimitive.content)
        assertEquals("2", data["iteration"]!!.jsonPrimitive.content)
        assertEquals("2.0", data["rir"]!!.jsonPrimitive.content)
        val sess = Json.parseToJsonElement(sent[0].second).jsonObject["data"]!!.jsonObject
        assertEquals("21", sess["day"]!!.jsonPrimitive.content) // what need_logs_to_advance keys on
        assertNull("queue drained", db.getNextCrudTransaction())
        db.close()
    }

    @Test
    fun transientFailureKeepsTransactionQueued() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val connector = WgerConnector(
            HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }),
            "https://wger.example",
            FakeTokens(),
            onRejected = {},
        )
        assertTrue(runCatching { connector.uploadData(db) }.isFailure)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        db.close()
    }

    @Test
    fun nonJsonSuccessKeepsTransactionQueued() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        for (body in listOf("<html>proxy login</html>", "", "[]")) {
            val connector = WgerConnector(
                HttpClient(MockEngine { respond(body, HttpStatusCode.OK) }),
                "https://wger.example",
                FakeTokens(),
                onRejected = {},
            )
            assertTrue(body, runCatching { connector.uploadData(db) }.isFailure)
            assertTrue("still queued", db.getNextCrudTransaction() != null)
        }
        db.close()
    }

    @Test
    fun permanentRejectionIsReportedAndCompleted() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val rejected = mutableListOf<String>()
        val connector = WgerConnector(
            HttpClient(MockEngine { respond("""{"error":"Routine not found"}""", HttpStatusCode.OK, json) }),
            "https://wger.example",
            FakeTokens(),
            onRejected = { r -> rejected += "${r.table}:${r.error}" },
        )
        connector.uploadData(db)
        assertEquals(1, rejected.size)
        assertNull(db.getNextCrudTransaction())
        db.close()
    }

    @Test
    fun credentialsComeFromWgerTokenEndpoint() = runBlocking {
        val engine = MockEngine { req ->
            assertEquals("/api/v2/powersync-token", req.url.encodedPath)
            respond("""{"token":"eyJ.jwt","powersync_url":"https://wger.example/ps/"}""", HttpStatusCode.OK, json)
        }
        val creds = WgerConnector(HttpClient(engine), "https://wger.example", FakeTokens(), onRejected = {}).fetchCredentials()
        assertEquals("https://wger.example/ps/", creds.endpoint)
        assertEquals("eyJ.jwt", creds.token)
    }

    @Test
    fun unauthorizedOnceRefreshesAndRetries() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val auth = mutableListOf<String?>()
        val engine = MockEngine { req ->
            auth += req.headers["Authorization"]
            if (auth.size == 1) respond("", HttpStatusCode.Unauthorized) else respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
        }
        val tokens = FakeTokens("at-1", refreshTo = "at-2")
        WgerConnector(HttpClient(engine), "https://wger.example", tokens, onRejected = {}).uploadData(db)
        assertEquals(1, tokens.refreshes)
        assertEquals(0, tokens.signIns)
        assertEquals(listOf("Bearer at-1", "Bearer at-2"), auth)
        assertNull("op completed", db.getNextCrudTransaction())
        db.close()
    }

    @Test
    fun unauthorizedTwiceNeedsSignInAndKeepsQueue() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        var requests = 0
        var accept = false
        val engine = MockEngine {
            requests++
            if (accept) respond("""{"status":"ok!"}""", HttpStatusCode.OK, json) else respond("", HttpStatusCode.Unauthorized)
        }
        val tokens = FakeTokens("at-1", refreshTo = "at-2")
        val connector = WgerConnector(HttpClient(engine), "https://wger.example", tokens, onRejected = {})
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is SignInRequiredException)
        assertEquals(1, tokens.signIns)
        assertEquals(2, requests)
        assertTrue("op not completed", db.getNextCrudTransaction() != null)
        // PowerSync retries uploadData; while the only token is the refused one, nothing is sent.
        repeat(3) { assertTrue(runCatching { connector.uploadData(db) }.isFailure) }
        assertEquals(2, requests)
        assertEquals(1, tokens.signIns)
        assertTrue(db.getNextCrudTransaction() != null)
        // After sign-in get() hands out a new token: the queue resumes.
        tokens.token = "at-new"
        accept = true
        connector.uploadData(db)
        assertEquals(3, requests)
        assertNull(db.getNextCrudTransaction())
        db.close()
    }

    // --- sync problems (Task 2) ---

    private fun health(db: PowerSyncDatabase) = SyncHealth(db, Clock.systemUTC())

    private fun connectorOver(db: PowerSyncDatabase, tokens: FakeTokens = FakeTokens("at-1", refreshTo = "at-2"), onRejected: suspend (CrudRejection) -> Unit = {}, handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        WgerConnector(HttpClient(MockEngine(handler)), "https://wger.example", tokens, health(db), onRejected)

    @Test
    fun aNetworkErrorRecordsUnreachableAndKeepsTheTransaction() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val connector = connectorOver(db) { throw java.net.ConnectException("refused") }
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is java.net.ConnectException)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.UNREACHABLE, health(db).current(SyncQueue.CRUD))
        assertNull(health(db).current(SyncQueue.HR))
        db.close()
    }

    @Test
    fun aServerErrorRecordsServerError() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val connector = connectorOver(db) { respond("", HttpStatusCode.ServiceUnavailable) }
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is UploadHttpException)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.SERVER_ERROR, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aForbiddenAnswerAsksForSignIn() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        var requests = 0
        val tokens = FakeTokens("at-1", refreshTo = "at-2")
        val rejected = RejectedUploads(db, clock)
        val connector = connectorOver(db, tokens, onRejected = rejected::park) { requests++; respond("", HttpStatusCode.Forbidden) }
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is SignInRequiredException)
        assertEquals(2, requests)
        assertEquals(1, tokens.refreshes)
        assertEquals(1, tokens.signIns)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertNull(health(db).current(SyncQueue.CRUD))
        assertEquals(0L, rejected.count())
        // A third attempt with the same (refused) token sends nothing.
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is SignInRequiredException)
        assertEquals(2, requests)
        assertEquals(1, tokens.signIns)
        db.close()
    }

    @Test
    fun aForbiddenThenOkUploads() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        var requests = 0
        val tokens = FakeTokens("at-1", refreshTo = "at-2")
        val connector = connectorOver(db, tokens) {
            requests++
            if (requests == 1) respond("", HttpStatusCode.Forbidden) else respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
        }
        connector.uploadData(db)
        assertEquals(0, tokens.signIns)
        assertNull("completed", db.getNextCrudTransaction())
        assertNull(health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aBadRequestIsServerError() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val connector = connectorOver(db) { respond("<p>bad</p>", HttpStatusCode.BadRequest) }
        val e = runCatching { connector.uploadData(db) }.exceptionOrNull()
        assertTrue(e is UploadHttpException && e.status == 400)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.SERVER_ERROR, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aLoginPageAnswerIsBadAnswerNotRejection() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        var rejected = 0
        val connector = connectorOver(db, onRejected = { rejected++ }) {
            respond("<html>", HttpStatusCode.OK, headersOf("Content-Type", "text/html"))
        }
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is NotJsonAnswerException)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.BAD_ANSWER, health(db).current(SyncQueue.CRUD))
        assertEquals(0, rejected)
        db.close()
    }

    @Test
    fun anOversizeAnswerIsBadAnswer() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val big = "{\"a\":\"" + "x".repeat(1 shl 20) + "\"}"
        val connector = connectorOver(db) { respond(big, HttpStatusCode.OK, json) }
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is NotJsonAnswerException)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.BAD_ANSWER, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun anEndlessAnswerIsBadAnswer() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val body = EndlessBody()
        val connector = connectorOver(db) { respond(body, HttpStatusCode.OK, json) }
        val e = kotlinx.coroutines.withTimeout(5_000) { runCatching { connector.uploadData(db) }.exceptionOrNull() }
        assertTrue(e is NotJsonAnswerException)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.BAD_ANSWER, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aDeclaredOversizeAnswerIsNotRead() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val body = EndlessBody()
        val connector = connectorOver(db) {
            respond(body, HttpStatusCode.OK, headersOf("Content-Type" to listOf("application/json"), "Content-Length" to listOf("1000000")))
        }
        val e = kotlinx.coroutines.withTimeout(5_000) { runCatching { connector.uploadData(db) }.exceptionOrNull() }
        assertTrue(e is NotJsonAnswerException)
        assertEquals(SyncProblem.BAD_ANSWER, health(db).current(SyncQueue.CRUD))
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(0L, body.taken.get())
        db.close()
    }

    @Test
    fun aCompletedUploadClearsTheProblem() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        health(db).failed(SyncQueue.CRUD, SyncProblem.UNREACHABLE)
        connectorOver(db) { respond("""{"status":"ok!"}""", HttpStatusCode.OK, json) }.uploadData(db)
        assertNull(health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aCredentialFailureRecordsAProblem() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val connector = connectorOver(db) { respond("", HttpStatusCode.InternalServerError) }
        assertTrue(runCatching { connector.fetchCredentials() }.exceptionOrNull() is UploadHttpException)
        assertEquals(SyncProblem.SERVER_ERROR, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    // --- parking refused uploads (Task 3) ---

    private val refusal = """{"error":"Validation failed","details":"x"}"""
    private val clock = MutableClock(Instant.parse("2026-11-01T10:00:00Z"))

    private suspend fun PowerSyncDatabase.queueSessions(vararg ids: String) {
        for (id in ids) execute("INSERT INTO manager_workoutsession (id, routine_id, day_id) VALUES (?, 7, 21)", listOf(id))
    }

    private fun parkingConnector(db: PowerSyncDatabase, rejected: RejectedUploads, handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        connectorOver(db, onRejected = rejected::park, handler = handler)

    private suspend fun PowerSyncDatabase.parkedRows() =
        getAll("SELECT table_name, row_id, op, sent, error, status FROM upload_rejected ORDER BY id") {
            listOf(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getLong(5).toString())
        }

    @Test
    fun aRefusalIsParkedWithTheBodySentBeforeTheTransactionCompletes() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val rejected = RejectedUploads(db, clock)
        val bodies = mutableListOf<String>()
        val connector = parkingConnector(db, rejected) { req ->
            bodies += (req.body as TextContent).text
            respond("""{"error":"Routine not found"}""", HttpStatusCode.OK, json)
        }
        connector.uploadData(db)
        assertNull(db.getNextCrudTransaction())
        assertEquals(1L, rejected.count())
        val row = db.parkedRows().single()
        assertEquals("manager_workoutsession", row[0])
        assertEquals("PUT", row[2])
        assertEquals(bodies.single(), row[3])
        assertTrue(row[4]!!.contains("Routine not found"))
        assertEquals("200", row[5])
        assertNull(health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aRetriedRefusalParksOnce() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val rejected = RejectedUploads(db, clock)
        var calls = 0
        // The park is stored, then the transaction is not completed (as when the process dies before tx.complete): PowerSync retries it.
        val connector = connectorOver(db, onRejected = { r -> rejected.park(r); if (++calls == 1) throw IllegalStateException("died") }) {
            respond(refusal, HttpStatusCode.OK, json)
        }
        assertTrue(runCatching { connector.uploadData(db) }.isFailure)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        connector.uploadData(db)
        assertEquals(2, calls)
        assertEquals(1L, rejected.count())
        assertNull(db.getNextCrudTransaction())
        db.close()
    }

    @Test
    fun aClientErrorStatusStaysQueued() = runBlocking {
        for (code in listOf(HttpStatusCode.UnprocessableEntity, HttpStatusCode.Gone, HttpStatusCode.PayloadTooLarge)) {
            val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
            db.queueSessions("a", "b")
            val rejected = RejectedUploads(db, clock)
            var parked = 0
            var requests = 0
            val connector = connectorOver(db, onRejected = { parked++; rejected.park(it) }) {
                requests++
                if (requests == 1) respond("""{"error":"x"}""", code, json) else respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
            }
            val first = db.getNextCrudTransaction()!!.transactionId
            val e = runCatching { connector.uploadData(db) }.exceptionOrNull()
            assertTrue("${code.value}: $e", e is UploadHttpException && e.status == code.value)
            assertEquals(first, db.getNextCrudTransaction()!!.transactionId)
            assertEquals(0L, rejected.count())
            assertEquals(0, parked)
            assertEquals(SyncProblem.SERVER_ERROR, health(db).current(SyncQueue.CRUD))
            db.close()
        }
    }

    @Test
    fun aProxyAnsweringBadRequestToEverythingKeepsEveryRow() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSessions("a", "b", "c")
        val rejected = RejectedUploads(db, clock)
        var parked = 0
        var requests = 0
        val connector = connectorOver(db, onRejected = { parked++; rejected.park(it) }) {
            requests++
            respond("<html>bad request</html>", HttpStatusCode.BadRequest)
        }
        val first = db.getNextCrudTransaction()!!.transactionId
        repeat(3) { assertTrue(runCatching { connector.uploadData(db) }.isFailure) }
        assertEquals(first, db.getNextCrudTransaction()!!.transactionId)
        assertEquals(0L, rejected.count())
        assertEquals(0, parked)
        assertEquals(3, requests)
        assertEquals(SyncProblem.SERVER_ERROR, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aRedirectStaysQueued() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val rejected = RejectedUploads(db, clock)
        val connector = parkingConnector(db, rejected) {
            respond("<html>moved</html>", HttpStatusCode.Found, headersOf("Location", "https://elsewhere.example/login"))
        }
        assertTrue(runCatching { connector.uploadData(db) }.isFailure)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        assertEquals(0L, rejected.count())
        assertEquals(SyncProblem.BAD_ANSWER, health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun aNotFoundAnswerStaysQueued() = runBlocking {
        for (code in listOf(HttpStatusCode.NotFound, HttpStatusCode.MethodNotAllowed)) {
            val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
            db.queueSession()
            val rejected = RejectedUploads(db, clock)
            val connector = parkingConnector(db, rejected) { respond("""{"error":"x"}""", code, json) }
            assertTrue(runCatching { connector.uploadData(db) }.isFailure)
            assertTrue("still queued", db.getNextCrudTransaction() != null)
            assertEquals(0L, rejected.count())
            assertEquals(SyncProblem.SERVER_ERROR, health(db).current(SyncQueue.CRUD))
            db.close()
        }
    }

    @Test
    fun aParkingFailureLeavesTheTransactionQueued() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val connector = connectorOver(db, onRejected = { throw IllegalStateException("disk") }) { respond(refusal, HttpStatusCode.OK, json) }
        assertTrue(runCatching { connector.uploadData(db) }.exceptionOrNull() is IllegalStateException)
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        db.close()
    }

    @Test
    fun aNonJsonAnswerIsNeverParked() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val rejected = RejectedUploads(db, clock)
        val connector = parkingConnector(db, rejected) { respond("<html>", HttpStatusCode.OK) }
        assertTrue(runCatching { connector.uploadData(db) }.isFailure)
        assertEquals(0L, rejected.count())
        assertTrue("still queued", db.getNextCrudTransaction() != null)
        db.close()
    }

    /** Answers as the wger view does: a PATCH or DELETE of a row it lacks is ok; a new row naming a refused parent is refused. */
    private fun wgerView(notFoundFor: String? = null): suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData = { req ->
        val sent = Json.parseToJsonElement((req.body as TextContent).text).jsonObject
        val table = sent["table"]!!.jsonPrimitive.content
        val id = sent["data"]!!.jsonObject["id"]!!.jsonPrimitive.content
        when {
            req.method == HttpMethod.Patch && id == notFoundFor -> respond("not found", HttpStatusCode.NotFound)
            req.method == HttpMethod.Put && (table == "manager_workoutlog" || id == "S") -> respond(refusal, HttpStatusCode.OK, json)
            else -> respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
        }
    }

    private suspend fun PowerSyncDatabase.queueParentAndChildren() {
        queueSessions("S")
        execute("UPDATE manager_workoutsession SET notes = 'n' WHERE id = 'S'")
        execute("INSERT INTO manager_workoutlog (id, session_id, exercise_id, routine_id, slot_entry_id) VALUES ('L', 'S', 73, 7, 300)")
        execute("DELETE FROM manager_workoutlog WHERE id = 'L'")
        queueSessions("T")
    }

    @Test
    fun aParkedParentDoesNotBlockTheQueue() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueParentAndChildren()
        val rejected = RejectedUploads(db, clock)
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val view = wgerView()
        val connector = parkingConnector(db, rejected) { req ->
            requests += req.method to Json.parseToJsonElement((req.body as TextContent).text).jsonObject["data"]!!.jsonObject["id"]!!.jsonPrimitive.content
            view(req)
        }
        var calls = 0
        while (db.getNextCrudTransaction() != null && calls < 5) { connector.uploadData(db); calls++ }
        assertNull(db.getNextCrudTransaction())
        assertEquals(5, calls)
        assertEquals(2L, rejected.count())
        assertEquals(HttpMethod.Put to "T", requests.last())
        assertNull(health(db).current(SyncQueue.CRUD))
        db.close()

        // A second server where the PATCH answers 404: that transaction stays queued.
        val db2 = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db2.queueParentAndChildren()
        val rejected2 = RejectedUploads(db2, clock)
        val blocked = parkingConnector(db2, rejected2, wgerView(notFoundFor = "S"))
        blocked.uploadData(db2)
        assertTrue(runCatching { blocked.uploadData(db2) }.isFailure)
        assertEquals(1L, rejected2.count())
        assertTrue("PATCH stays queued", db2.getNextCrudTransaction() != null)
        assertEquals(SyncProblem.SERVER_ERROR, health(db2).current(SyncQueue.CRUD))
        db2.close()
    }

    @Test
    fun aServerRefusingEveryOpParksThemAll() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSessions("a", "b", "c")
        val rejected = RejectedUploads(db, clock)
        val bodies = mutableListOf<String>()
        val connector = parkingConnector(db, rejected) { req ->
            bodies += (req.body as TextContent).text
            respond("""{"error":"x"}""", HttpStatusCode.OK, json)
        }
        repeat(3) { connector.uploadData(db) }
        assertEquals(3L, rejected.count())
        assertEquals(bodies.toSet(), db.parkedRows().map { it[3] }.toSet())
        assertNull(health(db).current(SyncQueue.CRUD))
        assertNull(db.getNextCrudTransaction())
        clock.now = clock.now.plus(java.time.Duration.ofDays(31))
        assertEquals(3, rejected.purge())
        assertEquals(0L, rejected.count())
        db.close()
    }

    @Test
    fun aLongRefusalIsTruncated() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val rejected = RejectedUploads(db, clock)
        val connector = parkingConnector(db, rejected) { respond("""{"error":"${"x".repeat(10_000)}"}""", HttpStatusCode.OK, json) }
        connector.uploadData(db)
        assertEquals(1L, rejected.count())
        val stored = db.parkedRows().single()[4]!!
        assertTrue(stored.length in 1..500)
        db.close()
    }

    @Test
    fun aRefusalIsNeverLogged() = runBlocking {
        val errorText = "refusal-text-7f3a"
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        db.queueSession()
        val records = mutableListOf<String>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(r: java.util.logging.LogRecord) { records += "${r.message} ${r.parameters?.joinToString()} ${r.thrown}" }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val root = java.util.logging.Logger.getLogger("")
        root.addHandler(handler)
        try {
            val rejected = RejectedUploads(db, clock)
            val bodies = mutableListOf<String>()
            val connector = parkingConnector(db, rejected) { req ->
                bodies += (req.body as TextContent).text
                respond("""{"error":"$errorText"}""", HttpStatusCode.OK, json)
            }
            connector.uploadData(db)
            assertEquals(1L, rejected.count())
            assertTrue(records.none { it.contains(errorText) || it.contains(bodies.single()) })
        } finally {
            root.removeHandler(handler)
        }
        db.close()
    }

    @Test
    fun uuid7IsTimeOrderedVersion7() {
        val a = uuid7(1_000)
        val b = uuid7(2_000)
        assertEquals('7', a[14])
        assertTrue(a < b)
    }

    // --- a PATCH of a missing log (0.2.2 Task 2) ---

    private val wgerNotFound = """{"detail": "Not found."}"""

    /** A session and a set, both uploaded; the set's id. */
    private suspend fun PowerSyncDatabase.uploadedSet(): Pair<GymStore, Pair<String, String>> {
        val store = GymStore(this, Clock.systemUTC(), ZoneId.of("America/New_York"))
        val start = Instant.parse("2026-10-20T17:00:00Z")
        val sid = store.startOrJoin(day, start)
        val id = store.logSet(sid, day, day.entries.single(), 8.0, 1, 62.5, 2, 1.0, start.plusSeconds(60))
        val ok = connectorOver(this) { respond("""{"status":"ok!"}""", HttpStatusCode.OK, json) }
        while (getNextCrudTransaction() != null) ok.uploadData(this)
        return store to (sid to id)
    }

    @Test
    fun aPatchOfAMissingRowIsParkedNotRetried() = runBlocking {
        for (contentType in listOf("application/json", "application/json; charset=utf-8")) {
            val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
            val (store, ids) = db.uploadedSet()
            val (sid, id) = ids
            store.updateLog(sid, id, 2, 1, LogChange(weight = 65.0))
            val rejected = RejectedUploads(db, clock)
            val sent = mutableListOf<HttpMethod>()
            var missing = true
            val connector = parkingConnector(db, rejected) {
                sent += it.method
                if (missing) respond(wgerNotFound, HttpStatusCode.NotFound, headersOf("Content-Type", contentType))
                else respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
            }
            val patch = db.getNextCrudTransaction()!!.transactionId
            connector.uploadData(db)
            assertEquals(contentType, 1L, rejected.count())
            assertTrue(db.getNextCrudTransaction()?.transactionId != patch)
            assertEquals(listOf(HttpMethod.Patch), sent)
            assertNull(health(db).current(SyncQueue.CRUD))
            missing = false
            store.logSet(sid, day, day.entries.single(), 7.0, 1, 62.5, 2, 1.0, Instant.parse("2026-10-20T17:05:00Z"))
            connector.uploadData(db)
            assertEquals(listOf(HttpMethod.Patch, HttpMethod.Put), sent)
            assertNull(db.getNextCrudTransaction())
            db.close()
        }
    }

    @Test
    fun aProxyStyle404OnAPatchStaysQueued() = runBlocking {
        val answers = listOf<Triple<String, String?, String>>(
            Triple("<html>Not Found</html>", "text/html", "html"),
            Triple("", null, "empty"),
            Triple("""{"error": "x"}""", "application/json", "no detail"),
        )
        for ((body, type, what) in answers) {
            val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
            val (store, ids) = db.uploadedSet()
            store.updateLog(ids.first, ids.second, 2, 1, LogChange(weight = 65.0))
            val rejected = RejectedUploads(db, clock)
            val bodies = mutableListOf<String>()
            val connector = parkingConnector(db, rejected) {
                bodies += (it.body as TextContent).text
                respond(body, HttpStatusCode.NotFound, if (type == null) headersOf() else headersOf("Content-Type", type))
            }
            val patch = db.getNextCrudTransaction()!!.transactionId
            assertTrue(what, runCatching { connector.uploadData(db) }.isFailure)
            assertEquals(what, 0L, rejected.count())
            assertEquals(what, patch, db.getNextCrudTransaction()!!.transactionId)
            assertTrue(what, runCatching { connector.uploadData(db) }.isFailure)
            assertEquals(what, 2, bodies.size)
            assertEquals(what, bodies[0], bodies[1])
            db.close()
        }
    }

    @Test
    fun aDetail404OnAnyOtherOpStaysQueued() = runBlocking {
        suspend fun check(what: String, queue: suspend PowerSyncDatabase.(GymStore, String, String) -> Unit) {
            val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
            val (store, ids) = db.uploadedSet()
            db.queue(store, ids.first, ids.second)
            val rejected = RejectedUploads(db, clock)
            var requests = 0
            val connector = parkingConnector(db, rejected) { requests++; respond(wgerNotFound, HttpStatusCode.NotFound, json) }
            val tx = db.getNextCrudTransaction()!!.transactionId
            assertTrue(what, runCatching { connector.uploadData(db) }.isFailure)
            assertEquals(what, 0L, rejected.count())
            assertEquals(what, tx, db.getNextCrudTransaction()!!.transactionId)
            assertTrue(what, runCatching { connector.uploadData(db) }.isFailure)
            assertEquals(what, 2, requests)
            db.close()
        }
        check("session PUT") { _, _, _ -> execute("INSERT INTO manager_workoutsession (id, routine_id, day_id) VALUES ('Z', 7, 21)") }
        check("session PATCH") { _, sid, _ -> execute("UPDATE manager_workoutsession SET notes = 'n' WHERE id = ?", listOf(sid)) }
        check("log PUT") { store, sid, _ ->
            store.logSet(sid, day, day.entries.single(), 7.0, 1, 62.5, 2, 1.0, Instant.parse("2026-10-20T17:05:00Z"))
        }
        check("log DELETE") { _, _, id -> execute("DELETE FROM manager_workoutlog WHERE id = ?", listOf(id)) }
    }

    @Test
    fun anEditedSetUploadsAsOnePatchOfTheChangedFields() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val (store, ids) = db.uploadedSet()
        val (sid, id) = ids
        val seen = mutableListOf<Pair<HttpMethod, String>>()
        val connector = connectorOver(db) {
            seen += it.method to (it.body as TextContent).text
            respond("""{"status":"ok!"}""", HttpStatusCode.OK, json)
        }
        while (db.getNextCrudTransaction() != null) connector.uploadData(db)
        seen.clear()
        assertEquals(LogUpdate.WRITTEN, store.updateLog(sid, id, 2, 1, LogChange(weight = 65.0)))
        while (db.getNextCrudTransaction() != null) connector.uploadData(db)
        assertEquals(1, seen.size)
        assertEquals(HttpMethod.Patch, seen.single().first)
        val body = Json.parseToJsonElement(seen.single().second).jsonObject
        assertEquals("manager_workoutlog", body["table"]!!.jsonPrimitive.content)
        val data = body["data"]!!.jsonObject
        assertEquals(setOf("id", "weight"), data.keys)
        assertEquals(id, data["id"]!!.jsonPrimitive.content)
        assertEquals(65.0, data["weight"]!!.jsonPrimitive.content.toDouble(), 0.0)
        db.close()
    }
}
