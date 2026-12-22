package io.github.barkerd427.wgerwear.core.time

/**
 * A monotonic millisecond clock for durations (Android: `SystemClock.elapsedRealtime`). Never the wall
 * clock: a time-zone change, NTP correction or the user setting the clock must not shorten or stretch
 * a rest timer, a timed session or the token store's reset offer.
 */
fun interface ElapsedClock {
    fun elapsedMs(): Long

    companion object {
        /** JVM fallback (tests, `:core` defaults); the watch passes `SystemClock::elapsedRealtime`. */
        val SYSTEM = ElapsedClock { System.nanoTime() / 1_000_000 }
    }
}
