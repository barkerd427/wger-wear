package io.github.barkerd427.wgerwear.work

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The run's connect-and-wait step: only a connection the run opens waits for its checkpoint. */
class ConnectAndCatchUpTest {
    @Test
    fun aHeldConnectionNeitherConnectsNorWaitsForACheckpoint() = runTest {
        val calls = mutableListOf<String>()
        val caughtUp = connectAndCatchUp(
            holdsConnection = true,
            connect = { calls += "connect" },
            awaitCheckpoint = { calls += "wait"; awaitCancellation() },
            timeoutMs = 60_000,
        )
        assertTrue("a held, caught-up connection is done at once", caughtUp)
        assertEquals("nothing connected or awaited", emptyList<String>(), calls)
        assertEquals("no virtual time passed", 0L, currentTime)
    }

    @Test
    fun aFreshConnectionConnectsThenWaitsForItsCheckpoint() = runTest {
        val calls = mutableListOf<String>()
        val caughtUp = connectAndCatchUp(
            holdsConnection = false,
            connect = { calls += "connect" },
            awaitCheckpoint = { calls += "wait" },
            timeoutMs = 60_000,
        )
        assertTrue(caughtUp)
        assertEquals(listOf("connect", "wait"), calls)
    }

    @Test
    fun aFreshConnectionWaitIsBoundedByTheBudget() = runTest {
        val caughtUp = connectAndCatchUp(
            holdsConnection = false,
            connect = {},
            awaitCheckpoint = { awaitCancellation() },
            timeoutMs = 60_000,
        )
        assertFalse("no checkpoint within the budget", caughtUp)
        assertEquals(60_000L, currentTime)
    }
}
