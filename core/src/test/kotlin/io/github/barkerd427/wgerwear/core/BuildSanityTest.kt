package io.github.barkerd427.wgerwear.core

import io.github.barkerd427.wgerwear.core.uuid.uuid7
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildSanityTest {
    @Test
    fun uuid7MatchesTheV7Format() {
        val re = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        repeat(50) { assertTrue(uuid7().let(re::matches)) }
    }

    @Test
    fun uuid7IsTimeOrdered() {
        val ids = listOf(1_000L, 2_000L, 3_000L, 1_700_000_000_000L).map { uuid7(it) }
        assertTrue(ids == ids.sorted())
    }
}
