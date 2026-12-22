package io.github.barkerd427.wgerwear.screenshots

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * docs/screenshots: every screen of [FIXTURES] (the TestPlans names, a 10.0.2.2 dev URL, synthetic bpm),
 * inside the app's own MaterialTheme + AppScaffold at the emulator's size, saved as round PNGs by
 * [Shots]. Needs no server. Regenerate with scripts/screenshots.sh.
 */
@RunWith(Parameterized::class)
class ScreenScreenshotsTest(private val name: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun names(): List<String> = FIXTURES.map { it.name }
    }

    @get:Rule val compose = createComposeRule()

    @Test
    fun shot() {
        val f = FIXTURES.single { it.name == name }
        compose.setContent { MaterialTheme { AppScaffold { f.content() } } }
        f.steps(compose)
        compose.onNodeWithText(f.mustShow, substring = true).assertExists()
        compose.waitForIdle()
        Shots.save(f.name, compose.onRoot().captureToImage().asAndroidBitmap())
        f.assertShown(compose) // after the shot: it may scroll
    }
}
