package io.github.barkerd427.wgerwear.session

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.session.Workout

const val PROGRESS_DOTS_TAG = "progress-dots"

/**
 * One dot per exercise of the day (§4.5): done filled in the accent colour, partly done half filled,
 * not started outlined; the current one larger and brighter, keeping its marking. Past [MAX_DOTS] the
 * current exercise's position ("3 / 12") in their place. Described for screen readers by [dotsDescription].
 */
@Composable
fun ProgressDots(workout: Workout, modifier: Modifier = Modifier) {
    val all = dots(workout)
    val description = dotsDescription(workout)
    Box(modifier.testTag(PROGRESS_DOTS_TAG).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        if (all.size > MAX_DOTS) {
            Text(positionText(workout), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                all.forEach { DotMark(it) }
            }
        }
    }
}

@Composable
private fun DotMark(dot: Dot) {
    val accent = MaterialTheme.colorScheme.primary.copy(alpha = if (dot.current) 1f else 0.65f)
    Canvas(Modifier.size(if (dot.current) 9.dp else 6.dp)) {
        val stroke = 1.2.dp.toPx()
        val r = size.minDimension / 2
        when (dot.fill) {
            DotFill.DONE -> drawCircle(accent, r)
            DotFill.PARTLY -> {
                drawArc(accent, 90f, 180f, useCenter = true, size = Size(r * 2, r * 2))
                drawCircle(accent, r - stroke / 2, style = Stroke(stroke))
            }
            DotFill.NONE -> drawCircle(accent, r - stroke / 2, center = Offset(r, r), style = Stroke(stroke))
        }
    }
}
