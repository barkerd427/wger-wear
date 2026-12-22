package io.github.barkerd427.wgerwear.session

import android.app.Application
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Task 7: the end screen keeps asking for an upload while it is shown, rows are pending and no hold runs. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EndScreenSyncTest {
    @Test fun kicksAtOnceThenEveryThirtySecondsWhilePending() = runTest {
        val times = mutableListOf<Long>()
        val job = launch { syncWhileVisible(MutableStateFlow(true), MutableStateFlow(false)) { times += currentTime } }
        advanceTimeBy(65_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf(0L, 30_000L, 60_000L), times)
    }

    @Test fun waitsForTheHoldThenKicksAtOnce() = runTest {
        val times = mutableListOf<Long>()
        val holding = MutableStateFlow(true)
        val job = launch { syncWhileVisible(MutableStateFlow(true), holding) { times += currentTime } }
        advanceTimeBy(100_000)
        runCurrent()
        assertEquals(emptyList<Long>(), times)
        holding.value = false
        runCurrent()
        assertEquals(listOf(100_000L), times)
        advanceTimeBy(31_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf(100_000L, 130_000L), times)
    }

    @Test fun stopsWhenNothingIsPending() = runTest {
        val times = mutableListOf<Long>()
        val pending = MutableStateFlow(true)
        val job = launch { syncWhileVisible(pending, MutableStateFlow(false)) { times += currentTime } }
        advanceTimeBy(45_000)
        runCurrent()
        pending.value = false
        advanceTimeBy(120_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf(0L, 30_000L), times)
    }

    @Test fun aNewResumeKicksAtOnce() = runTest {
        val times = mutableListOf<Long>()
        val pending = MutableStateFlow(true)
        val holding = MutableStateFlow(false)
        val first = launch { syncWhileVisible(pending, holding) { times += currentTime } }
        advanceTimeBy(10_000)
        first.cancel()
        advanceTimeBy(2_000)
        val second = launch { syncWhileVisible(pending, holding) { times += currentTime } }
        runCurrent()
        second.cancel()
        assertEquals(listOf(0L, 12_000L), times)
    }

    @Test fun aFailingKickDoesNotEndTheLoop() = runTest {
        val times = mutableListOf<Long>()
        var failed = false
        val job = launch {
            syncWhileVisible(MutableStateFlow(true), MutableStateFlow(false)) {
                times += currentTime
                if (!failed) {
                    failed = true
                    throw IllegalStateException("boom")
                }
            }
        }
        advanceTimeBy(65_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf(0L, 30_000L, 60_000L), times)
    }
}
