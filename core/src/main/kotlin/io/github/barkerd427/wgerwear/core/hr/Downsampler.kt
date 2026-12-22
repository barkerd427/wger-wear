package io.github.barkerd427.wgerwear.core.hr

import java.time.Instant

/** Bucket width in seconds per HR kind: 5 s medians for workouts, every second for the talk test. */
fun bucketFor(kind: String): Int = when (kind) {
    "workout" -> 5
    "talk_test" -> 1
    else -> throw IllegalArgumentException("unknown HR kind $kind")
}

private fun bucketStart(t: Instant, bucketS: Int): Long = Math.floorDiv(t.epochSecond, bucketS.toLong()) * bucketS

/** Median rounded half up (bpm are non-negative). */
private fun median(bpms: List<Int>): Int {
    val s = bpms.sorted()
    val n = s.size
    return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2] + 1) / 2
}

/**
 * One sample per bucket: buckets aligned to whole UTC multiples of [bucketS] seconds, the median bpm
 * (rounded half up), t = the bucket start. Samples outside 30–250 bpm never enter a bucket.
 * `bucketS = 1` therefore keeps at most one sample per second.
 */
fun downsample(samples: List<HrSample>, bucketS: Int): List<HrSample> {
    require(bucketS >= 1)
    return samples.filter(HrContract::valid)
        .groupBy { bucketStart(it.t, bucketS) }
        .toSortedMap()
        .map { (start, inBucket) -> HrSample(Instant.ofEpochSecond(start), median(inBucket.map { it.bpm })) }
}

/**
 * [downsample] as samples arrive: [add] returns the closed bucket's sample when [s] opens a later
 * bucket, [flush] closes the open one. A sample older than the open bucket is dropped (its bucket was
 * already emitted), as is an invalid one.
 */
class BucketBuffer(private val bucketS: Int) {
    init {
        require(bucketS >= 1)
    }

    private var start: Long? = null
    private val bpms = mutableListOf<Int>()

    fun add(s: HrSample): HrSample? {
        if (!HrContract.valid(s)) return null
        val b = bucketStart(s.t, bucketS)
        val open = start
        return when {
            open == null -> { start = b; bpms += s.bpm; null }
            b == open -> { bpms += s.bpm; null }
            b < open -> null
            else -> close().also { start = b; bpms += s.bpm }
        }
    }

    fun flush(): HrSample? = if (start == null) null else close()

    private fun close(): HrSample {
        val out = HrSample(Instant.ofEpochSecond(start!!), median(bpms))
        start = null
        bpms.clear()
        return out
    }
}
