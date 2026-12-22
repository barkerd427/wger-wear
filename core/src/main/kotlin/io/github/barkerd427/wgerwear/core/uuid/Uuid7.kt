package io.github.barkerd427.wgerwear.core.uuid

import java.security.SecureRandom
import java.util.UUID

/**
 * The 12-bit `rand_a` value (the bits right after the version nibble) that marks an id minted by the
 * watch: `xxxxxxxx-xxxx-7a7c-....`. Logs and stop sessions carry it as provenance evidence (F2).
 */
const val WATCH_TAG = 0xA7C

private val defaultRandom = SecureRandom()

/**
 * wger generates UUIDv7 for sessions/logs; the id is writable, so the device mints it offline.
 * An untagged id never carries [WATCH_TAG] by chance (it is re-rolled), so the tag stays meaningful
 * for ids this app mints.
 */
fun uuid7(nowMs: Long = System.currentTimeMillis(), rnd: SecureRandom = defaultRandom): String {
    while (true) {
        val id = build(nowMs, rnd, tag = null)
        if (!isWatchTagged(id)) return id
    }
}

/** A UUIDv7 whose `rand_a` is [WATCH_TAG]. */
fun uuid7Tagged(nowMs: Long = System.currentTimeMillis(), rnd: SecureRandom = defaultRandom): String =
    build(nowMs, rnd, tag = WATCH_TAG)

fun isWatchTagged(id: String): Boolean = id.length >= 18 && id.substring(14, 18).lowercase() == "7a7c"

private fun build(nowMs: Long, rnd: SecureRandom, tag: Int?): String {
    val bytes = ByteArray(16).also(rnd::nextBytes)
    for (i in 0 until 6) bytes[i] = (nowMs ushr (40 - 8 * i)).toByte()
    if (tag == null) {
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte()
    } else {
        bytes[6] = (0x70 or (tag ushr 8)).toByte()
        bytes[7] = (tag and 0xFF).toByte()
    }
    bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
    var msb = 0L
    var lsb = 0L
    for (i in 0 until 8) msb = (msb shl 8) or (bytes[i].toLong() and 0xFF)
    for (i in 8 until 16) lsb = (lsb shl 8) or (bytes[i].toLong() and 0xFF)
    return UUID(msb, lsb).toString()
}
