package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import io.ktor.utils.io.writeFully
import com.powersync.inMemory
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.prepareGet
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.time.Clock

class SyncProblemTest {
    @Test
    fun classification() {
        assertEquals(SyncProblem.UNREACHABLE, syncProblemOf(java.net.UnknownHostException("x")))
        assertEquals(SyncProblem.UNREACHABLE, syncProblemOf(java.net.ConnectException("x")))
        assertEquals(SyncProblem.UNREACHABLE, syncProblemOf(java.net.SocketTimeoutException("x")))
        assertEquals(SyncProblem.SERVER_ERROR, syncProblemOf(UploadHttpException(502, "upload")))
        assertEquals(SyncProblem.SERVER_ERROR, syncProblemOf(UploadHttpException(404, "upload")))
        assertEquals(SyncProblem.BAD_ANSWER, syncProblemOf(UploadHttpException(302, "upload")))
        assertEquals(SyncProblem.BAD_ANSWER, syncProblemOf(NotJsonAnswerException("upload")))
        assertEquals(SyncProblem.SERVER_ERROR, syncProblemOf(IllegalStateException("x")))
        assertNull(syncProblemOf(kotlinx.coroutines.CancellationException("x")))
        assertNull(syncProblemOf(SignInRequiredException()))
    }

    @Test
    fun statusClasses() {
        assertEquals(UploadStatus.SUCCESS, uploadStatusOf(201))
        listOf(401, 403).forEach { assertEquals("$it", UploadStatus.KEEP, uploadStatusOf(it)) }
        listOf(100, 301, 302, 307, 400, 404, 405, 408, 409, 410, 413, 415, 422, 425, 429, 451, 500, 503).forEach {
            assertEquals("$it", UploadStatus.TRANSIENT, uploadStatusOf(it))
        }
    }

    @Test
    fun theExceptionMessagesCarryNoBody() {
        assertEquals("upload: HTTP 502", UploadHttpException(502, "upload").message)
    }

    private fun health(
        db: PowerSyncDatabase,
        writes: MutableList<Pair<String, String?>>? = null,
    ) = SyncHealth(db, Clock.systemUTC()) { key, value ->
        writes?.add(key to value)
        if (value == null) db.execute("DELETE FROM kv WHERE id = ?", listOf(key)) else kvSet(db, key, value)
    }

    @Test
    fun queuesKeepTheirOwnRecord() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val h = health(db)
        h.failed(SyncQueue.CRUD, SyncProblem.UNREACHABLE)
        h.failed(SyncQueue.HR, SyncProblem.SERVER_ERROR)
        h.succeeded(SyncQueue.HR)
        assertEquals(SyncProblem.UNREACHABLE, h.current(SyncQueue.CRUD))
        assertNull(h.current(SyncQueue.HR))
        db.close()
    }

    @Test
    fun aRepeatedFailureWritesOnce() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val writes = mutableListOf<Pair<String, String?>>()
        val h = health(db, writes)
        repeat(2) { h.failed(SyncQueue.CRUD, SyncProblem.UNREACHABLE) }
        repeat(2) { h.succeeded(SyncQueue.CRUD) }
        assertEquals(listOf("sync_problem_crud" to "UNREACHABLE", "sync_problem_crud" to null), writes)
        db.close()
    }

    @Test
    fun aStoppedRunRestoreOnlyUndoesTheNamedProblem() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val h = health(db)
        h.failed(SyncQueue.HR, SyncProblem.SERVER_ERROR)
        val snap = h.snapshot()
        assertEquals(mapOf(SyncQueue.CRUD to null, SyncQueue.HR to "SERVER_ERROR"), snap)
        h.failed(SyncQueue.CRUD, SyncProblem.UNREACHABLE)
        h.failed(SyncQueue.HR, SyncProblem.UNREACHABLE)
        h.restore(snap, SyncProblem.UNREACHABLE)
        assertNull(h.current(SyncQueue.CRUD))
        assertEquals(SyncProblem.SERVER_ERROR, h.current(SyncQueue.HR))
        db.close()
    }

    @Test
    fun anUnknownStoredProblemReadsAsNone() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        kvSet(db, "sync_problem_crud", "BACKGROUND_LIMIT")
        assertNull(health(db).current(SyncQueue.CRUD))
        db.close()
    }

    @Test
    fun watchReportsOnlyQueuesWithAProblem() = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val h = health(db)
        h.failed(SyncQueue.HR, SyncProblem.BAD_ANSWER)
        kvSet(db, "sync_problem_crud", "BACKGROUND_LIMIT")
        assertEquals(mapOf(SyncQueue.HR to SyncProblem.BAD_ANSWER), h.watch().first())
        db.close()
    }

    @Test
    fun aBoundedReadStopsWithinOneChunkOfTheLimit() = runBlocking {
        val body = EndlessBody()
        assertNull(kotlinx.coroutines.withTimeout(5_000) { body.readBounded(MAX_ANSWER_BYTES) })
        assertTrue("took ${body.taken.get()}", body.taken.get() <= 65_537 + body.chunkSize)
    }

    @Test
    fun aBoundedReadReturnsASmallBody() = runBlocking {
        val ch = io.ktor.utils.io.ByteChannel(autoFlush = true)
        ch.writeFully("{}".toByteArray())
        ch.close()
        assertEquals("{}", String(ch.readBounded(MAX_ANSWER_BYTES)!!))
    }

    private suspend fun statement(handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine(handler)).prepareGet("https://wger.example/x")

    private val jsonHeaders404 = io.ktor.http.headersOf("Content-Type", "application/json")

    @Test
    fun anOversize404IsNotRead() = runBlocking {
        val endless = EndlessBody()
        val undeclared = kotlinx.coroutines.withTimeout(5_000) {
            statement { respond(endless, io.ktor.http.HttpStatusCode.NotFound, jsonHeaders404) }.answer()
        }
        assertEquals(404, undeclared.status)
        assertNull(undeclared.json)
        val declaredBody = EndlessBody()
        val declared = kotlinx.coroutines.withTimeout(5_000) {
            statement {
                respond(
                    declaredBody, io.ktor.http.HttpStatusCode.NotFound,
                    io.ktor.http.headersOf("Content-Type" to listOf("application/json"), "Content-Length" to listOf("1000000")),
                )
            }.answer()
        }
        assertNull(declared.json)
        assertEquals(0L, declaredBody.taken.get())
    }

    @Test
    fun a404BodyIsReadAndOtherStatusesAreNot() = runBlocking {
        val notFound = statement { respond("""{"detail":"x"}""", io.ktor.http.HttpStatusCode.NotFound, jsonHeaders404) }.answer()
        assertEquals("x", notFound.json!!["detail"]!!.jsonPrimitive.content)
        assertEquals("application/json", notFound.contentType)
        for (code in listOf(io.ktor.http.HttpStatusCode.InternalServerError, io.ktor.http.HttpStatusCode.BadRequest)) {
            val a = statement { respond("""{"detail":"x"}""", code, jsonHeaders404) }.answer()
            assertNull("${code.value}", a.json)
        }
    }
}
