package io.github.barkerd427.wgerwear.record

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barkerd427.wgerwear.R
import io.github.barkerd427.wgerwear.core.record.RECORDING_SAVED
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.session.HR_OFF
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The talk-test recording screens: a full-screen Stop is displayed (not scrolled away) on every screen
 * where the recording runs or is about to; Stop shows the chat's `talk_safety`; the watch asks nothing
 * itself, it only says to answer the assistant in chat.
 */
@RunWith(AndroidJUnit4::class)
class RecordHrScreenTest {
    @get:Rule val compose = createComposeRule()
    private val res = InstrumentationRegistry.getInstrumentation().targetContext.resources
    private val copy = talkCopy(res)
    private fun s(id: Int) = res.getString(id)

    private fun show(
        state: RecordState, hr: HrDisplay = HrDisplay.Fresh(112), now: Long = 0, onStop: () -> Unit = {},
    ) = compose.setContent {
        RecordHrScreen(state, hr = hr, nowElapsedMs = now, onStop = onStop, onContinue = {}, onClose = {})
    }

    private fun stopShown() = compose.onNodeWithTag(RECORD_STOP_TAG).assertIsDisplayed()

    @Test
    fun stopOnTheStartingScreen() {
        show(RecordState.Idle)
        stopShown()
    }

    @Test
    fun recordingShowsStageClockBpmAndStop() {
        val stageMs = copy.talkStageMinutes * 60_000L
        show(RecordState.Recording(startedAtElapsedMs = 0, stageMinutes = copy.talkStageMinutes), now = stageMs + 65_000)
        compose.onNodeWithText("Stage 2 · 1:05").assertExists()
        compose.onNodeWithText("♥ 112 bpm").assertExists()
        compose.onNodeWithText(s(R.string.record_answer_in_chat)).assertExists()
        stopShown()
    }

    @Test
    fun stopOnTheHeartRateOffScreen() {
        show(RecordState.Recording(0, 3), hr = HrDisplay.Off)
        compose.onNodeWithText(HR_OFF).assertExists()
        stopShown()
    }

    @Test
    fun stopOnTheIdlePrompt() {
        show(RecordState.IdlePrompt(0, 3), now = 30 * 60_000L)
        compose.onNodeWithText(s(R.string.record_still)).assertExists()
        compose.onNodeWithText(s(R.string.record_continue)).assertExists()
        stopShown()
    }

    @Test
    fun stopIsOneTap() {
        var stops = 0
        show(RecordState.Recording(0, 3), onStop = { stops++ })
        compose.onNodeWithTag(RECORD_STOP_TAG).performClick()
        assertEquals(1, stops)
    }

    @Test
    fun stoppedShowsTheChatsSafetyText() {
        show(RecordState.Stopped(copy.talkSafety))
        compose.onNodeWithText(copy.talkSafety).assertExists()
    }

    /** Fix M7: a completed recording is neutral; the safety text is only for a Stop or an early end. */
    @Test
    fun aCompletedRecordingSaysSavedWithoutTheSafetyText() {
        show(RecordState.Stopped(RECORDING_SAVED))
        compose.onNodeWithText(RECORDING_SAVED).assertExists()
        compose.onNodeWithText(copy.talkSafety).assertDoesNotExist()
    }

    /** Review focus 5: the end shows the chat's `talk_safety` and offers only Close, no Symptoms. */
    @Test
    fun stopShowsTalkSafetyAndOnlyClose() {
        show(RecordState.Stopped(copy.talkSafety))
        compose.onNodeWithText(copy.talkSafety).assertExists()
        compose.onNodeWithText(s(R.string.record_close)).performScrollTo().assertExists() // scroll to the last item first
        compose.onAllNodesWithText("Symptoms", substring = true).assertCountEquals(0)
    }
}
