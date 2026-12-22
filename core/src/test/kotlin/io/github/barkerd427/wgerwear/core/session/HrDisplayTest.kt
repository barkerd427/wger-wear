package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.sync.MutableClock
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HrDisplayTest {
    private val now = Instant.parse("2026-11-24T18:00:00Z")

    @Test
    fun freshUpToFifteenSecondsThenStale() {
        assertEquals(HrDisplay.Fresh(112), hrDisplay(true, HrReading(112, now.minusSeconds(15)), HrAvailability.AVAILABLE, now))
        assertEquals(HrDisplay.Stale(112), hrDisplay(true, HrReading(112, now.minusMillis(15_001)), HrAvailability.AVAILABLE, now))
    }

    @Test
    fun availabilityWinsOverTheLastNumber() {
        assertEquals(HrDisplay.OffWrist, hrDisplay(true, HrReading(112, now), HrAvailability.OFF_BODY, now))
        assertEquals(HrDisplay.NoSignal, hrDisplay(true, HrReading(112, now), HrAvailability.UNAVAILABLE, now))
        assertEquals(HrDisplay.Fresh(112), hrDisplay(true, HrReading(112, now), HrAvailability.ACQUIRING, now))
        assertEquals(HrDisplay.Off, hrDisplay(false, HrReading(112, now), HrAvailability.OFF_BODY, now))
        assertEquals(HrDisplay.Waiting, hrDisplay(true, null, HrAvailability.AVAILABLE, now))
    }

    @Test
    fun unknownAvailabilityShowsTheReadingAsItIs() {
        assertEquals(HrDisplay.Fresh(90), hrDisplay(true, HrReading(90, now), HrAvailability.UNKNOWN, now))
        assertEquals(HrDisplay.Stale(90), hrDisplay(true, HrReading(90, now.minusSeconds(20)), HrAvailability.UNKNOWN, now))
        assertEquals(HrDisplay.Waiting, hrDisplay(true, null, HrAvailability.UNKNOWN, now))
    }

    @Test
    fun aFutureSampleIsFresh() {
        assertEquals(HrDisplay.Fresh(99), hrDisplay(true, HrReading(99, now.plusSeconds(30)), HrAvailability.AVAILABLE, now))
    }

    @Test
    fun theFlowTurnsStaleWithoutANewSample() = runTest {
        val clock = MutableClock(now)
        val seen = mutableListOf<HrDisplay>()
        hrDisplays(
            MutableStateFlow(true), MutableStateFlow(HrReading(112, now)), MutableStateFlow(HrAvailability.AVAILABLE),
            clock, tickMs = 1_000,
        ).onEach { seen += it }.launchIn(backgroundScope)
        runCurrent()
        assertEquals(HrDisplay.Fresh(112), seen.last())
        clock.now = now.plusSeconds(16)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(HrDisplay.Stale(112), seen.last())
        assertEquals("distinct values only", listOf(HrDisplay.Fresh(112), HrDisplay.Stale(112)), seen)
    }
}
