package io.github.barkerd427.wgerwear.core.sync

import com.powersync.PowerSyncDatabase
import com.powersync.inMemory
import io.github.barkerd427.wgerwear.core.model.fixture
import io.github.barkerd427.wgerwear.core.model.parseDateSequenceGym
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineCacheTest {
    private val t0 = Instant.parse("2026-10-26T12:00:00Z")
    private val names = mapOf(73L to "bench", 475L to "pullup", 1698L to "row", 615L to "squat", 1104L to "walking")

    private class Server {
        val paths = mutableListOf<String>()
        val auth = mutableListOf<String?>()
        var status: (String) -> HttpStatusCode = { HttpStatusCode.OK }
    }

    private fun withCache(test: suspend CoroutineScope.(RoutineCache, Server, MutableClock, FakeTokens) -> Unit) = runBlocking {
        val db = PowerSyncDatabase.inMemory(wgerWatchSchema, this)
        val server = Server()
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            server.paths += path
            server.auth += req.headers["Authorization"]
            val status = server.status(path)
            if (status != HttpStatusCode.OK) return@MockEngine respond("{}", status, jsonHeaders)
            when {
                path == "/api/v2/routine/2/date-sequence-gym/" -> respond(fixture("date-sequence-gym.json"), HttpStatusCode.OK, jsonHeaders)
                path.startsWith("/api/v2/exerciseinfo/") -> {
                    val id = path.removePrefix("/api/v2/exerciseinfo/").trimEnd('/').toLong()
                    respond(fixture("exerciseinfo-${names.getValue(id)}.json"), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected $path")
            }
        }
        val clock = MutableClock(t0)
        val tokens = FakeTokens()
        try {
            test(RoutineCache(HttpClient(engine), "https://wger.example", tokens, db, clock), server, clock, tokens)
        } finally {
            db.close()
        }
    }

    private val expected = parseDateSequenceGym(fixture("date-sequence-gym.json"), 2).toList()

    @Test
    fun refreshStoresPlanAndExerciseNames() = withCache { cache, server, _, _ ->
        assertNull(cache.cached(2))
        val days = cache.refresh(2)
        assertEquals(expected, days)
        assertEquals(14, days.size)
        assertEquals(expected to t0, cache.cached(2))
        assertEquals("Bench Press", cache.exerciseName(73))
        assertEquals("Barbell Row (Overhand)", cache.exerciseName(1698))
        assertEquals("Walking", cache.exerciseName(1104))
        assertNull(cache.exerciseName(1))
        assertEquals(1 + 5, server.paths.size)
        assertTrue(server.auth.all { it == "Bearer at-1" })
    }

    @Test
    fun namesAreFetchedOnce() = withCache { cache, server, clock, _ ->
        cache.refresh(2)
        clock.now = t0.plus(1, ChronoUnit.HOURS)
        cache.refresh(2)
        assertEquals(1 + 5 + 1, server.paths.size)
        assertEquals(expected to clock.now, cache.cached(2))
    }

    @Test
    fun failedRefreshKeepsCache() = withCache { cache, server, clock, _ ->
        cache.refresh(2)
        clock.now = t0.plus(3, ChronoUnit.HOURS)
        server.status = { HttpStatusCode.ServiceUnavailable }
        assertTrue(runCatching { cache.refresh(2) }.isFailure)
        assertEquals(expected to t0, cache.cached(2)) // stale but kept; the UI says "may have changed"
    }

    @Test
    fun missingExerciseNameDoesNotBlockPlan() = withCache { cache, server, _, _ ->
        server.status = { if (it == "/api/v2/exerciseinfo/615/") HttpStatusCode.NotFound else HttpStatusCode.OK }
        assertEquals(expected, cache.refresh(2))
        assertEquals(expected to t0, cache.cached(2))
        assertNull(cache.exerciseName(615))
        assertEquals("Bench Press", cache.exerciseName(73))
        server.status = { HttpStatusCode.OK }
        cache.refresh(2)
        assertEquals("Squats", cache.exerciseName(615)) // retried on the next refresh
    }

    @Test
    fun purgeDropsEntriesOlderThanKeepDays() = withCache { cache, _, clock, _ ->
        cache.refresh(2)
        clock.now = t0.plus(14, ChronoUnit.DAYS)
        cache.purge()
        assertEquals(expected to t0, cache.cached(2))
        clock.now = t0.plus(14, ChronoUnit.DAYS).plusSeconds(1)
        cache.purge()
        assertNull(cache.cached(2))
    }

    @Test
    fun unauthorizedOnceRefreshesAndRetries() = withCache { cache, server, _, tokens ->
        var first = true
        server.status = { if (first) { first = false; HttpStatusCode.Unauthorized } else HttpStatusCode.OK }
        assertEquals(expected, cache.refresh(2))
        assertEquals(1, tokens.refreshes)
        assertEquals(0, tokens.signIns)
        assertEquals(listOf("Bearer at-1", "Bearer at-2"), server.auth.take(2))
    }

    @Test
    fun unauthorizedTwiceNeedsSignIn() = withCache { cache, server, _, tokens ->
        server.status = { HttpStatusCode.Unauthorized }
        assertTrue(runCatching { cache.refresh(2) }.exceptionOrNull() is SignInRequiredException)
        assertEquals(1, tokens.signIns)
        assertEquals(2, server.paths.size)
        assertNull(cache.cached(2))
    }
}
