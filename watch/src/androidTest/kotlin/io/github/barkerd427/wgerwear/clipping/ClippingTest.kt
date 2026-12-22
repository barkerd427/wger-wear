package io.github.barkerd427.wgerwear.clipping

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import io.github.barkerd427.wgerwear.record.RECORD_STOP_TAG
import io.github.barkerd427.wgerwear.record.STOP_MIN_HEIGHT
import io.github.barkerd427.wgerwear.screenshots.FIXTURES
import io.github.barkerd427.wgerwear.screenshots.assertShown
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.SemanticsMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * §4.6: no text is cut by the round edge when a screen first appears. Every clip-checked first-appearance, opened-scrolled,
 * start-scrolled or end-scrolled fixture of [FIXTURES], on a 192 dp round screen and at the emulator's own size, at font scale 1.0 and
 * at [LARGEST_FONT_SCALE]; on the talk test's Stop layouts, Stop is at least [STOP_MIN_HEIGHT] tall. Run alone with
 * `scripts/emulator-tests.sh -Pandroid.testInstrumentationRunnerArguments.class=io.github.barkerd427.wgerwear.clipping.ClippingTest`.
 */
@RunWith(Parameterized::class)
class ClippingTest(private val fixture: String, private val size: String, private val scale: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = FIXTURES.filter { it.firstAppearance || it.atEnd || it.atStart }.flatMap { f ->
            listOf("192", "native").flatMap { size -> listOf("1.0", LARGEST_FONT_SCALE.toString()).map { arrayOf<Any>(f.name, size, it) } }
        }
    }

    /** The fixtures laid out by the talk test's StopLayout (text above a full-width Stop). */
    private val STOP_FIXTURES = setOf("talk-test-idle", "talk-test-recording", "talk-test-still")

    @get:Rule val compose = createComposeRule()

    @Test
    fun nothingIsCut() {
        val f = FIXTURES.single { it.name == fixture }
        compose.setContent { DeviceFrame(if (size == "192") SMALL_ROUND else null, scale.toFloat()) { f.content() } }
        f.steps(compose)
        compose.onNodeWithText(f.mustShow, substring = true).assertExists()
        if (f.opensScrolled) {
            // An exercise page with logged sets opens on its face, below its start, on purpose: checked as it
            // appears, at the opening position; only then must scrolling back move it.
            assertEquals(emptyList<String>(), clippedLines(compose, atEnd = f.atEnd))
            stopKeepsItsHeight()
            f.assertShown(compose)
            val (before, after) = scrollBack()
            assertNotEquals("opened below its start", before, after)
            return
        }
        if (f.firstAppearance || f.atStart) {
            // A first appearance (or a list scrolled to its top) is checked as it is, nothing scrolled: no scroller can
            // scroll back toward its start. (A Wear lazy list's scroll value is not 0 at its start, so the value itself
            // proves nothing.)
            val (before, after) = scrollBack()
            assertEquals(if (f.atStart) "not at its start" else "scrolled at first appearance", before, after)
        }
        assertEquals(emptyList<String>(), clippedLines(compose, atEnd = f.atEnd))
        stopKeepsItsHeight()
        f.assertShown(compose)
    }

    /** The talk test's Stop keeps a button's minimum height at every size and font scale. */
    private fun stopKeepsItsHeight() {
        if (fixture in STOP_FIXTURES) compose.onNodeWithTag(RECORD_STOP_TAG).assertHeightIsAtLeast(STOP_MIN_HEIGHT)
    }

    /** Every vertical scroller's value, then each scrolled back toward its start and the values again. */
    private fun scrollBack(): Pair<List<Float>, List<Float>> {
        val scrollers = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange), useUnmergedTree = true)
        val before = scrollers.fetchSemanticsNodes().map { it.config[SemanticsProperties.VerticalScrollAxisRange].value() }
        before.indices.forEach { i -> scrollers[i].performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -100_000f) } }
        compose.waitForIdle()
        val after = scrollers.fetchSemanticsNodes().map { it.config[SemanticsProperties.VerticalScrollAxisRange].value() }
        return before to after
    }
}
