package io.github.barkerd427.wgerwear.session

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [roundBand]: where a line kept a given inset from both sides fits a round screen (docs/testing.md, Clipping). */
class RoundBandTest {
    @Test fun wear36() {
        // 227 dp: 12 dp scaffold side padding + 14 dp label inset; half-band √(113.5² − 87.5²) = 72.3 dp.
        assertEquals(RoundBand(42.dp, 42.dp), roundBand(227, 227, round = true, inset = 26.dp))
    }

    @Test fun smallRound() {
        // 192 dp: 10 dp + 14 dp; half-band √(96² − 72²) = 63.5 dp.
        assertEquals(RoundBand(33.dp, 33.dp), roundBand(192, 192, round = true, inset = 24.dp))
    }

    @Test fun squareScreensNeedNoBand() {
        assertNull(roundBand(192, 192, round = false, inset = 24.dp))
    }
}
