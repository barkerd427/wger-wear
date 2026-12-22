package io.github.barkerd427.wgerwear.clipping

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.RoundScreen
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.WindowSize
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import kotlin.math.hypot
import io.github.barkerd427.wgerwear.session.roundBand
import io.github.barkerd427.wgerwear.session.roundTextSide
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * "Largest" in the Wear OS font size settings. Confirmed on `wear36` (2026-11-17): Settings > Display >
 * Display size & text > Font size, Increase until the slider reads "Largest", then
 * `adb shell settings get system font_scale` = 1.24 (steps 1.0, 1.06, 1.12, 1.18, 1.24); the same value
 * as androidx.wear.tooling.preview's WearPreviewFontScales.
 */
const val LARGEST_FONT_SCALE = 1.24f

/** The smallest round Wear OS screen the app is checked on. */
val SMALL_ROUND = DpSize(192.dp, 192.dp)

/** The tag of [DeviceFrame]'s box: its bounds are the screen [clippedLines] measures against. */
const val DEVICE_FRAME_TAG = "device-frame"

/** The frame's list text inset ([roundTextSide] under the frame's overrides): the inset of the bottom strip. */
private val ListInsetKey = SemanticsPropertyKey<Dp>("ListInset")

/** Corners this close to the circle (in px) still count as inside it. */
private const val TOLERANCE_PX = 0.5f

/**
 * Wraps [content] like the app (MaterialTheme, AppScaffold) under the device overrides; [size] null =
 * the emulator's own size. A round screen at [fontScale]; with a [size], `ForcedSize` lays the content
 * out at that size and `WindowSize` makes `LocalConfiguration` and `LocalWindowInfo` report it too, which
 * Wear's scaffolds and responsive paddings read (`ForcedSize` alone changes only the layout).
 */
@Composable
fun DeviceFrame(size: DpSize?, fontScale: Float, content: @Composable () -> Unit) {
    var override = DeviceConfigurationOverride.RoundScreen(true) then DeviceConfigurationOverride.FontScale(fontScale)
    if (size != null) {
        override = override then DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.WindowSize(size)
    }
    DeviceConfigurationOverride(override) {
        val inset = roundTextSide()
        Box(
            Modifier.testTag(DEVICE_FRAME_TAG).semantics { this[ListInsetKey] = inset }
                .then(if (size != null) Modifier.size(size) else Modifier.fillMaxSize()),
        ) {
            MaterialTheme { AppScaffold { content() } }
        }
    }
}

/**
 * One description per drawn line of text that is cut by the round edge of the frame; empty = no
 * clipping (§4.6). Every node of the unmerged tree with a text layout ([under]: only those inside a node
 * matching it) contributes its lines, each line's box from the layout (not the node's bounds, which are
 * full-width rectangles) moved by the node's position and cut to the part that is drawn (the node's bounds
 * clipped by its ancestors; a line clipped away entirely is not drawn). A line is cut when one of its
 * corners lies outside the frame's circle (centre = the frame's centre, radius = half its smaller side).
 * Lines outside scrolling content are always checked. A line inside vertically scrolling content (its
 * nearest ancestor with a vertical scroll axis range) is not checked when its box reaches into the bottom
 * strip where content scrolls in under the round edge and that ancestor can still scroll it out: the strip
 * is one height per frame, below the bottom of the [roundBand] for the lists' text inset ([roundTextSide],
 * the band `RoundList` uses); "can scroll it out" is, for a plain scroll (pixels), a remaining scroll of at
 * least the line's depth below the bottom of the band for the line's own side inset (it can be scrolled to where it
 * fits inside the circle), and for a lazy list (its range is not in pixels) any remaining
 * scroll. A line scrolled up under the round top edge is the mirror image: not checked while its ancestor can
 * still scroll it back down to where it fits (a plain scroll: far enough to reach the band's top for the line's
 * inset; a lazy list: any scroll back, for a line above that band top), so a list scrolled to its end is checked at
 * its last rows. That exemption applies only when [atEnd] (a list scrolled to its end): a screen as it first
 * appears is checked line by line, whatever its scroller reports (a short Wear lazy list reports a scroll value
 * above 0 at its start). The curved time has no text layout node and is
 * thereby excluded.
 */
fun clippedLines(rule: ComposeContentTestRule, under: SemanticsMatcher? = null, atEnd: Boolean = false): List<String> {
    rule.waitForIdle()
    val frame = rule.onNodeWithTag(DEVICE_FRAME_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    val cx = frame.center.x
    val cy = frame.center.y
    val radius = min(frame.width, frame.height) / 2f
    val density = rule.density.density
    val frameNode = rule.onNodeWithTag(DEVICE_FRAME_TAG, useUnmergedTree = true).fetchSemanticsNode()
    val listInset = frameNode.config[ListInsetKey]
    // The top (px) of the bottom strip where scrolling content scrolls in under the round edge.
    val stripTop = roundBand((frame.width / density).roundToInt(), (frame.height / density).roundToInt(), true, listInset)
        ?.let { frame.bottom - it.belowBottom.value * density } ?: frame.bottom
    var matcher = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
    if (under != null) matcher = matcher and hasAnyAncestor(under)
    val out = mutableListOf<String>()
    for (node in rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val origin = node.positionInRoot
        val scroller = generateSequence(node.parent) { it.parent }.firstOrNull { SemanticsProperties.VerticalScrollAxisRange in it.config }
        val range = scroller?.config?.get(SemanticsProperties.VerticalScrollAxisRange)
        val lazy = scroller != null && SemanticsProperties.CollectionInfo in scroller.config
        // Whether the scrolling ancestor can bring a line whose bottom is at [b] up out of the strip.
        // A pixel scroll must bring the line up to where it fits the circle at its OWN side inset: the bottom
        // of the [roundBand] for that inset (a full-width line fits only at the screen's middle).
        fun scrollsOut(b: Float, l: Float, r: Float): Boolean {
            if (range == null || range.reverseScrolling) return false
            val left = range.maxValue() - range.value()
            if (lazy) return left > 0f
            val inset = maxOf(0f, minOf(l - frame.left, frame.right - r)) / density
            val bandBottom = roundBand((frame.width / density).roundToInt(), (frame.height / density).roundToInt(), true, inset.dp)
                ?.let { frame.bottom - it.belowBottom.value * density } ?: frame.bottom
            return left >= b - bandBottom
        }
        // The mirror image at the top: a line scrolled up under the round top edge is not cut while the ancestor
        // can scroll it back down to where it fits (the top of the [roundBand] for the line's own side inset).
        fun scrolledPast(t: Float, l: Float, r: Float): Boolean {
            if (!atEnd || range == null || range.reverseScrolling) return false
            val back = range.value()
            val inset = maxOf(0f, minOf(l - frame.left, frame.right - r)) / density
            val bandTop = roundBand((frame.width / density).roundToInt(), (frame.height / density).roundToInt(), true, inset.dp)
                ?.let { frame.top + it.top.value * density } ?: frame.top
            if (t >= bandTop) return false // where it is, scrolling back would not make it fit
            if (lazy) return back > 0f
            return back >= bandTop - t
        }
        // The node's bounds clipped by its ancestors (a list's viewport): only that part of a line is drawn.
        val shown = node.boundsInRoot
        for (layout in layouts) {
            val text = layout.layoutInput.text.text
            for (i in 0 until layout.lineCount) {
                val l = maxOf(origin.x + layout.getLineLeft(i), shown.left)
                val r = minOf(origin.x + layout.getLineRight(i), shown.right)
                val t = maxOf(origin.y + layout.getLineTop(i), shown.top)
                val b = minOf(origin.y + layout.getLineBottom(i), shown.bottom)
                if (r <= l || b <= t) continue // empty, or clipped away: nothing drawn
                if (b > stripTop && scrollsOut(b, l, r)) continue // in the strip that scrolls under the round bottom edge
                if (t < frame.top + frame.height * 0.5f && scrolledPast(t, l, r)) continue // scrolled up under the round top edge
                val outside = listOf(Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b))
                    .filter { hypot(it.x - cx, it.y - cy) > radius + TOLERANCE_PX }
                if (outside.isEmpty()) continue
                val line = text.substring(layout.getLineStart(i), layout.getLineEnd(i, visibleEnd = true))
                out += "\"$line\" box [%.1f, %.1f, %.1f, %.1f] in frame [%.1f, %.1f, %.1f, %.1f]: corner(s) %s outside the circle (r %.1f)".format(
                    l, t, r, b, frame.left, frame.top, frame.right, frame.bottom,
                    outside.joinToString { "(%.1f, %.1f)".format(it.x, it.y) }, radius,
                )
            }
        }
    }
    return out
}
