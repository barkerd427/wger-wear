package io.github.barkerd427.wgerwear.session

import androidx.wear.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import io.github.barkerd427.wgerwear.core.session.HrReading
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The heart-rate display ticks only while the app is STARTED, and re-evaluates at once on return. */
@RunWith(AndroidJUnit4::class)
class HrDisplayLifecycleTest {
    @get:Rule val compose = createComposeRule()

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val base = Instant.parse("2026-11-24T18:00:00Z")

    /** A clock that counts how often it is read and can be moved. */
    private class CountingClock(@Volatile var now: Instant) : Clock() {
        val reads = AtomicInteger()
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): Clock = this
        override fun instant(): Instant {
            reads.incrementAndGet()
            return now
        }
    }

    @Test
    fun noTicksBelowStartedAndAnOldReadingShowsAtOnceOnReturn() {
        val owner = Owner()
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        val clock = CountingClock(base)
        val reading = MutableStateFlow<HrReading?>(HrReading(112, base))
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val hr = rememberHrDisplay(MutableStateFlow(true), reading, MutableStateFlow(HrAvailability.AVAILABLE), clock, owner)
                Text(hrText(hr))
            }
        }
        compose.onNodeWithText("♥ 112").assertExists()
        compose.mainClock.advanceTimeBy(2_500)
        assertTrue("ticks while resumed", clock.reads.get() >= 3)

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        val before = clock.reads.get()
        clock.now = base.plusSeconds(60)
        compose.mainClock.advanceTimeBy(2_500)
        assertEquals("no tick while below STARTED", before, clock.reads.get())

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.onNodeWithText("♥ 112 · old").assertExists()
    }
}
