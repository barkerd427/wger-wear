package io.github.barkerd427.wgerwear.core.uuid

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Uuid7Test {
    @Test
    fun taggedIdCarriesWatchTagInRandA() {
        val id = uuid7Tagged(1_700_000_000_000)
        assertEquals("7a7c", id.substring(14, 18))
        assertTrue(isWatchTagged(id))
        assertTrue(isWatchTagged(id.uppercase()))
        assertEquals(7, UUID.fromString(id).version())
        assertEquals(2, UUID.fromString(id).variant())
        assertEquals("018bcfe56800", id.replace("-", "").substring(0, 12)) // 48-bit ms timestamp kept
    }

    @Test
    fun plainUuid7IsNeverTagged() {
        repeat(20_000) { assertFalse(isWatchTagged(uuid7(1_000))) }
    }

    @Test
    fun watchTagConstant() {
        assertEquals(0xA7C, WATCH_TAG)
    }
}
