package io.github.barkerd427.wgerwear.core.hr

import java.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** One heart-rate reading: a UTC instant and an integer bpm. */
data class HrSample(val t: Instant, val bpm: Int)

/** What `extra_data` says about the producer. [app] is `wger-wear/<version>`. */
data class HrDevice(val vendor: String, val model: String, val app: String)

/**
 * The heart-rate adapter contract (docs/hr-adapter-contract.md): one wger measurement per sample in
 * the user's `heart_rate` category, `source = "device"`, `date` = the sample instant (UTC), `value` =
 * integer bpm in [MIN_BPM]..[MAX_BPM], `external_id` = a UUIDv7 per sample, and `extra_data` =
 * [extraData], at most [MAX_EXTRA_BYTES] UTF-8 bytes.
 */
object HrContract {
    const val SOURCE = "device"
    const val MIN_BPM = 30
    const val MAX_BPM = 250
    const val MAX_EXTRA_BYTES = 1000
    const val CATEGORY_NAME = "Heart rate"
    const val CATEGORY_UNIT = "bpm"
    const val METRIC_TYPE = "heart_rate"
    val KINDS = setOf("workout", "talk_test")

    fun valid(s: HrSample): Boolean = s.bpm in MIN_BPM..MAX_BPM

    /**
     * Compact JSON `{"v":1,"vendor","model","app","kind","session"}`. When it would exceed
     * [MAX_EXTRA_BYTES], `model` is shortened first, then `vendor`, then `app` (never `v`, `kind`,
     * `session`). Asserted to fit.
     */
    fun extraData(vendor: String, model: String, app: String, kind: String, session: String?): String {
        var v = vendor
        var m = model
        var a = app
        fun render() = buildJsonObject {
            put("v", JsonPrimitive(1))
            put("vendor", JsonPrimitive(v))
            put("model", JsonPrimitive(m))
            put("app", JsonPrimitive(a))
            put("kind", JsonPrimitive(kind))
            put("session", session?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()
        fun size(s: String) = s.toByteArray(Charsets.UTF_8).size

        var out = render()
        for (field in 0..2) {
            while (size(out) > MAX_EXTRA_BYTES) {
                val cur = when (field) { 0 -> m; 1 -> v; else -> a }
                if (cur.isEmpty()) break
                // Cut by the excess (at least one code point), never splitting a surrogate pair.
                val excess = size(out) - MAX_EXTRA_BYTES
                var keep = (cur.length - maxOf(1, excess / 4)).coerceAtLeast(0)
                if (keep > 0 && Character.isHighSurrogate(cur[keep - 1])) keep--
                val next = cur.substring(0, keep)
                when (field) { 0 -> m = next; 1 -> v = next; else -> a = next }
                out = render()
            }
        }
        check(size(out) <= MAX_EXTRA_BYTES) { "extra_data over $MAX_EXTRA_BYTES bytes" }
        return out
    }
}
