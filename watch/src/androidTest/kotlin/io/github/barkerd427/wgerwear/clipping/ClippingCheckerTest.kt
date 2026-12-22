package io.github.barkerd427.wgerwear.clipping

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.session.roundBand
import io.github.barkerd427.wgerwear.session.roundTextSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Proves [clippedLines] and [DeviceFrame] before [ClippingTest] relies on them. */
@RunWith(AndroidJUnit4::class)
class ClippingCheckerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aLineInTheCornerIsReported() {
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { Box(Modifier.fillMaxSize()) { Text("corner text", Modifier.align(Alignment.TopStart)) } } }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aCentredLineIsNotReported() {
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { Box(Modifier.fillMaxSize()) { Text("ok", Modifier.align(Alignment.Center)) } } }
        assertEquals(emptyList<String>(), clippedLines(compose))
    }

    /**
     * A screen-high box with "corner text" at its bottom-left corner, scrolling when [scrolls]; [below]
     * more content under it (with [below] > 0 dp the content is taller than the frame and can scroll).
     */
    @Composable
    private fun LowCornerLine(scrolls: Boolean, below: Dp = 0.dp) {
        Column(Modifier.fillMaxSize().then(if (scrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
            Box(Modifier.fillMaxWidth().height(SMALL_ROUND.height)) {
                Text("corner text", Modifier.align(Alignment.BottomStart))
            }
            Spacer(Modifier.height(below))
        }
    }

    @Test fun aCutLineLowInScrollingContentIsNotReported() {
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { LowCornerLine(scrolls = true, below = 100.dp) } }
        assertEquals(emptyList<String>(), clippedLines(compose))
    }

    @Test fun aCutLineLowInScrollingContentThatCannotScrollIsReported() {
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { LowCornerLine(scrolls = true) } }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aCutLineLowInContentThatCannotScrollItOutIsReported() {
        // 10 dp left to scroll: not enough to lift the line out of the strip.
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { LowCornerLine(scrolls = true, below = 10.dp) } }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aWideCutLineInScrollingContentAboveTheStripIsReported() {
        // A near-full-width line at about 62 % of the height: above the strip, which is one height for
        // the frame (the lists' inset), whatever the line's own width.
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Spacer(Modifier.height(SMALL_ROUND.height * 0.62f))
                    Text("W".repeat(60), Modifier.fillMaxWidth(), maxLines = 1, softWrap = false)
                    Spacer(Modifier.height(SMALL_ROUND.height))
                }
            }
        }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aFullWidthLineInTheStripThatCannotReachItsOwnBandIsReported() {
        // The line's bottom is 2 dp below the strip top and the scroll left is exactly that far: it could
        // be lifted to the strip top, but a full-width line fits the circle only at its middle (its own band).
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                val strip = roundBand(192, 192, true, roundTextSide())!!.belowBottom
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Spacer(Modifier.height(SMALL_ROUND.height - strip - 2.dp))
                    Text("W".repeat(60), Modifier.fillMaxWidth(), maxLines = 1, softWrap = false)
                    Spacer(Modifier.height(strip))
                }
            }
        }
        assertEquals(1, clippedLines(compose).size)
    }

    /** "corner text" at the left edge [at] below the content's start, the content scrolled [by] px down from its start. */
    @Composable
    private fun HighCornerLine(at: Dp, by: Int) {
        val state = rememberScrollState()
        LaunchedEffect(by) { state.scrollTo(by) }
        Column(Modifier.fillMaxSize().verticalScroll(state)) {
            Spacer(Modifier.height(at))
            Text("corner text")
            Spacer(Modifier.height(SMALL_ROUND.height * 2))
        }
    }

    @Test fun aCutLineHighInContentScrolledPastItIsNotReported() {
        // 120 dp down, scrolled 90 dp (180 px at 2 px per dp): the line is now 30 dp from the top, under the round
        // edge, and the scroll back (90 dp) is more than it needs to reach the middle, where a line at the edge fits.
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { HighCornerLine(at = 120.dp, by = 180) } }
        assertEquals(emptyList<String>(), clippedLines(compose, atEnd = true))
    }

    @Test fun aCutLineHighInContentScrolledPastItIsReportedUnlessAtTheEnd() {
        // The same scroll as above, checked as a first appearance: the exemption is only for lists scrolled to their end.
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { HighCornerLine(at = 120.dp, by = 180) } }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aCutLineHighInContentThatCannotBeScrolledBackIsReported() {
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { HighCornerLine(at = 30.dp, by = 0) } }
        assertEquals(1, clippedLines(compose, atEnd = true).size)
    }

    @Test fun aCutLineHighInContentScrolledBackTooLittleIsReported() {
        // 30 dp from the top after a 10 dp scroll: 10 dp back is not enough to reach the middle.
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { HighCornerLine(at = 40.dp, by = 20) } }
        assertEquals(1, clippedLines(compose, atEnd = true).size)
    }

    @Test fun aCutHeaderOfALazyListAtFirstAppearanceIsReported() {
        // A short Wear lazy list reports a scroll value above 0 as it first appears: that must not excuse a header
        // the round sides cut, above the middle, as if it had been scrolled up there.
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                TransformingLazyColumn(Modifier.fillMaxSize(), state = rememberTransformingLazyColumnState()) {
                    item { Text("W".repeat(60), Modifier.fillMaxWidth(), maxLines = 1, softWrap = false) }
                    item { Text("row") }
                }
            }
        }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun theSameLineOutsideScrollingContentIsReported() {
        compose.setContent { DeviceFrame(SMALL_ROUND, 1f) { LowCornerLine(scrolls = false) } }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aCutLineHighInScrollingContentIsReported() {
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Box(Modifier.fillMaxWidth().height(SMALL_ROUND.height)) { Text("corner text", Modifier.align(Alignment.TopStart)) }
                }
            }
        }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aLineBelowTheScreenIsReportedOutsideScrollingContent() {
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                Box(Modifier.fillMaxSize()) { Text("bottom", Modifier.align(Alignment.TopCenter).offset(y = SMALL_ROUND.height - 4.dp)) }
            }
        }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun aLineHiddenByAClipIsNotReported() {
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                Box(Modifier.fillMaxWidth().height(100.dp).clipToBounds()) {
                    Text("corner text", Modifier.align(Alignment.TopStart).offset(y = 150.dp))
                }
            }
        }
        assertEquals(emptyList<String>(), clippedLines(compose))
    }

    @Test fun aClippedLineIsReportedWhenItsDrawnPartIsCut() {
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                Box(Modifier.fillMaxWidth().height(30.dp).clipToBounds()) {
                    Text("corner text", Modifier.align(Alignment.TopStart).offset(y = 20.dp))
                }
            }
        }
        assertEquals(1, clippedLines(compose).size)
    }

    @Test fun theFrameReportsTheForcedSize() {
        var width = 0
        var height = 0
        var round = false
        var window = 0.dp
        compose.setContent {
            DeviceFrame(SMALL_ROUND, 1f) {
                width = LocalConfiguration.current.screenWidthDp
                height = LocalConfiguration.current.screenHeightDp
                round = LocalConfiguration.current.isScreenRound
                window = LocalWindowInfo.current.containerDpSize.width
            }
        }
        compose.waitForIdle()
        assertEquals(192, width)
        assertEquals(192, height)
        assertTrue(round)
        assertEquals(192.dp, window)
        compose.onNodeWithTag(DEVICE_FRAME_TAG, useUnmergedTree = true).assertWidthIsEqualTo(192.dp)
    }

    @Test fun theFrameAppliesTheFontScale() {
        var fontScale = 0f
        compose.setContent { DeviceFrame(null, LARGEST_FONT_SCALE) { fontScale = LocalDensity.current.fontScale } }
        compose.waitForIdle()
        assertEquals(LARGEST_FONT_SCALE, fontScale)
    }
}
