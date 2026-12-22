package io.github.barkerd427.wgerwear.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.record.RecordHrScreen
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The 500 ms clocks of the timed and talk-test screens run only while the screen is STARTED. */
@RunWith(AndroidJUnit4::class)
class ElapsedClockLifecycleTest {
    @get:Rule val compose = createComposeRule()

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    /** An elapsed clock that counts its reads and can be moved. */
    private class CountingElapsed(@Volatile var now: Long) : () -> Long {
        val reads = AtomicInteger()
        override fun invoke(): Long {
            reads.incrementAndGet()
            return now
        }
    }

    private fun check(first: String, second: String, content: @Composable (() -> Long) -> Unit, elapsed: CountingElapsed, owner: Owner) {
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) { content(elapsed) }
        }
        compose.onNodeWithText(first).assertExists()
        compose.mainClock.advanceTimeBy(2_500)
        assertTrue("reads while resumed", elapsed.reads.get() >= 3)

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        val before = elapsed.reads.get()
        elapsed.now = 125_000
        compose.mainClock.advanceTimeBy(2_500)
        assertEquals("no reads below STARTED", before, elapsed.reads.get())

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        compose.onNodeWithText(second).assertExists()
    }

    @Test
    fun theTimedClockStopsBelowStartedAndIsFreshOnReturn() {
        val owner = Owner()
        check("1:05", "2:05", { e ->
            TimedScreen(SessionState.Timed(ExerciseKind.WALK, 30, "", 0), hr = HrDisplay.Off, elapsed = e, onFinish = {})
        }, CountingElapsed(65_000), owner)
    }

    @Test
    fun theTalkTestClockStopsBelowStartedAndIsFreshOnReturn() {
        val owner = Owner()
        check("Stage 1 · 1:05", "Stage 1 · 2:05", { e ->
            RecordHrScreen(
                RecordState.Recording(0, 3), hr = HrDisplay.Off, elapsed = e,
                onStop = {}, onContinue = {}, onClose = {},
            )
        }, CountingElapsed(65_000), owner)
    }

    @Test
    fun aFixedTimeStartsNoLoop() {
        val owner = Owner()
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        val elapsed = CountingElapsed(65_000)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                RecordHrScreen(
                    RecordState.Recording(0, 3), hr = HrDisplay.Off, nowElapsedMs = 0, elapsed = elapsed,
                    onStop = {}, onContinue = {}, onClose = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(2_500)
        assertEquals("a fixed time never reads the clock", 0, elapsed.reads.get())
    }
}
