package io.github.barkerd427.wgerwear.core.hr

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownsamplerTest {
    private val t0 = Instant.parse("2026-11-01T22:00:00Z")
    private fun s(sec: Long, bpm: Int, ms: Long = 0) = HrSample(t0.plusSeconds(sec).plusMillis(ms), bpm)

    @Test
    fun fiveSecondMedianAligned() {
        val input = listOf(s(6, 91), s(2, 100), s(3, 110), s(4, 120), s(5, 90), s(12, 130))
        assertEquals(
            listOf(s(0, 110), s(5, 91), s(10, 130)), // median of 90 and 91 is 90.5 -> 91 (half up)
            downsample(input, 5),
        )
        // Alignment is to whole UTC multiples of the bucket, not to the first sample.
        assertEquals(listOf(HrSample(Instant.parse("2026-11-01T22:00:05Z"), 100)), downsample(listOf(s(7, 100, ms = 999)), 5))
    }

    @Test
    fun oneSecondDedupes() {
        val input = listOf(s(0, 100, ms = 100), s(0, 102, ms = 900), s(1, 104, ms = 200), s(1, 99, ms = 300), s(1, 101, ms = 400))
        assertEquals(listOf(s(0, 101), s(1, 101)), downsample(input, 1))
    }

    @Test
    fun emptyIsEmpty() {
        assertEquals(emptyList<HrSample>(), downsample(emptyList(), 5))
        assertNull(BucketBuffer(5).flush())
    }

    @Test
    fun invalidSamplesNeverEnterABucket() {
        assertEquals(listOf(s(0, 120)), downsample(listOf(s(0, 0), s(1, 120), s(2, 260)), 5))
        assertEquals(emptyList<HrSample>(), downsample(listOf(s(0, 0)), 5))
    }

    @Test
    fun bucketBufferEmitsClosedBucketMedianAndFlushes() {
        val input = (0L..12L).map { s(it, 100 + (it * 7 % 11).toInt()) }
        val buf = BucketBuffer(5)
        val emitted = input.mapNotNull { buf.add(it) }
        assertEquals(listOf(t0, t0.plusSeconds(5)), emitted.map { it.t })
        val last = buf.flush()!!
        assertEquals(t0.plusSeconds(10), last.t)
        assertNull(buf.flush())
        assertEquals(downsample(input, 5), emitted + last)
    }

    @Test
    fun bucketForKind() {
        assertEquals(5, bucketFor("workout"))
        assertEquals(1, bucketFor("talk_test"))
    }
}
