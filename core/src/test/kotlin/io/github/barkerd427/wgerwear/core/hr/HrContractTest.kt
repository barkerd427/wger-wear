package io.github.barkerd427.wgerwear.core.hr

import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HrContractTest {
    private val session = "0192f0a0-0000-7000-8000-000000000001"

    @Test
    fun extraDataShape() {
        assertEquals(
            """{"v":1,"vendor":"Google","model":"Pixel Watch 3","app":"wger-wear/0.1.0","kind":"workout","session":"$session"}""",
            HrContract.extraData("Google", "Pixel Watch 3", "wger-wear/0.1.0", "workout", session),
        )
        assertEquals(
            """{"v":1,"vendor":"Google","model":"Pixel Watch 3","app":"wger-wear/0.1.0","kind":"talk_test","session":null}""",
            HrContract.extraData("Google", "Pixel Watch 3", "wger-wear/0.1.0", "talk_test", null),
        )
    }

    @Test
    fun extraDataUnder1000BytesWithLongModel() {
        for (model in listOf("M".repeat(5_000), "é".repeat(2_000), "😀".repeat(800))) {
            val s = HrContract.extraData("Samsung", model, "wger-wear/0.1.0", "workout", session)
            assertTrue("${s.toByteArray().size} bytes", s.toByteArray(Charsets.UTF_8).size <= HrContract.MAX_EXTRA_BYTES)
            val o = Json.parseToJsonElement(s).jsonObject
            assertEquals(1, o["v"]!!.jsonPrimitive.int)
            assertEquals("Samsung", o["vendor"]!!.jsonPrimitive.content)
            assertEquals("wger-wear/0.1.0", o["app"]!!.jsonPrimitive.content)
            assertEquals("workout", o["kind"]!!.jsonPrimitive.content)
            assertEquals(session, o["session"]!!.jsonPrimitive.content)
            val kept = o["model"]!!.jsonPrimitive.content
            assertTrue("model truncated, not dropped", kept.isNotEmpty() && model.startsWith(kept))
        }
        // Even absurd vendor/app strings end up within the limit.
        val s = HrContract.extraData("V".repeat(3_000), "M".repeat(3_000), "A".repeat(3_000), "talk_test", null)
        assertTrue(s.toByteArray().size <= 1000)
        assertEquals(JsonNull, Json.parseToJsonElement(s).jsonObject["session"])
        assertEquals(1000, HrContract.MAX_EXTRA_BYTES)
    }

    @Test
    fun validRange30to250() {
        val t = Instant.parse("2026-11-01T22:00:00Z")
        assertEquals(30, HrContract.MIN_BPM)
        assertEquals(250, HrContract.MAX_BPM)
        assertEquals("device", HrContract.SOURCE)
        for (bpm in listOf(30, 31, 120, 249, 250)) assertTrue("$bpm", HrContract.valid(HrSample(t, bpm)))
        for (bpm in listOf(-1, 0, 29, 251, 260, 1000)) assertFalse("$bpm", HrContract.valid(HrSample(t, bpm)))
    }
}
