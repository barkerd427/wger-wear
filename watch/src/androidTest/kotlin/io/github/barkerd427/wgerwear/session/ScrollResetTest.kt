package io.github.barkerd427.wgerwear.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.auth.SignInActions
import io.github.barkerd427.wgerwear.auth.SignInScreen
import io.github.barkerd427.wgerwear.clipping.DeviceFrame
import io.github.barkerd427.wgerwear.clipping.LARGEST_FONT_SCALE
import io.github.barkerd427.wgerwear.clipping.SMALL_ROUND
import io.github.barkerd427.wgerwear.core.auth.DeviceCode
import io.github.barkerd427.wgerwear.home.HomeScreen
import io.github.barkerd427.wgerwear.home.HomeState
import io.github.barkerd427.wgerwear.home.HomeUi
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A screen whose states share one list starts each new state from its top, not at the scroll position
 * the previous state was left at. On a 192 dp screen at the largest font, so the lists scroll.
 */
@RunWith(AndroidJUnit4::class)
class ScrollResetTest {
    @get:Rule val compose = createComposeRule()

    private fun displayed(text: String) = runCatching { compose.onNodeWithText(text, substring = true).assertIsDisplayed() }.isSuccess

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true))
    }

    @Test
    fun signInShowsANewStateFromItsTop() {
        val actions = SignInActions(
            phone = { awaitCancellation() },
            deviceStart = { DeviceCode("redacted", "WXYZ-2345", "http://10.0.2.2:8000/identity/o/device", null, 5, 300) },
            deviceAwait = { awaitCancellation() },
            testToken = { error("not used") },
            onSignedIn = {},
        )
        compose.setContent { DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { SignInScreen(actions) } }
        scrollTo("Use test token")
        assertFalse("the list must have scrolled the header away for this test to prove anything", displayed("wger"))
        scrollTo("Use a code instead")
        compose.onNodeWithText("Use a code instead").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("wger").assertIsDisplayed()
        compose.onNodeWithText("Open http://10.0.2.2", substring = true).assertIsDisplayed()
    }

    @Test
    fun homeShowsANewStateFromItsTop() {
        var ui by mutableStateOf(HomeUi(HomeState.Workout("Push A", "Bench press", stale = true), HomeUi.HR_REFUSED))
        compose.setContent {
            DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { HomeScreen(ui, onSignIn = {}, onSignOut = {}, notice = "Nothing to start today") }
        }
        scrollTo("Sign out")
        assertFalse("the list must have scrolled the header away for this test to prove anything", displayed("Push A"))
        ui = HomeUi(HomeState.Rest(stale = true), HomeUi.HR_REFUSED)
        compose.waitForIdle()
        compose.onNodeWithText("Rest day").assertIsDisplayed()
    }
}
