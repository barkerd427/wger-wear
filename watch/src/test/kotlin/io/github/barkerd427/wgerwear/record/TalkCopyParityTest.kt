package io.github.barkerd427.wgerwear.record

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element

/**
 * `res/values/talk.xml` is the compiled-in copy of family-assistant's `watch_copy.json` (copied
 * verbatim into `src/test/resources`). Every resource in talk.xml must equal the fixture value of the
 * same name, as the app resolves it; the fixture may hold more keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TalkCopyParityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fixture = Json.parseToJsonElement(
        javaClass.getResourceAsStream("/watch_copy.json")!!.readBytes().decodeToString(),
    ).jsonObject

    private fun talkXmlNames(): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/talk.xml"))
        val root = doc.documentElement
        return (0 until root.childNodes.length).map { root.childNodes.item(it) }.filterIsInstance<Element>()
            .associate { it.getAttribute("name") to it.tagName }
    }

    @Test
    fun everyTalkXmlValueEqualsTheFixture() {
        val names = talkXmlNames()
        assertEquals(setOf("talk_safety", "talk_stage_minutes", "talk_max_stages"), names.keys)
        for ((name, tag) in names) {
            val id = context.resources.getIdentifier(name, if (tag == "integer") "integer" else "string", context.packageName)
            val expected = fixture.getValue(name) as JsonPrimitive
            when (tag) {
                "integer" -> assertEquals(name, expected.int, context.resources.getInteger(id))
                "string" -> assertEquals(name, expected.content, context.getString(id))
                else -> throw AssertionError("unexpected <$tag> $name in talk.xml")
            }
        }
    }

    @Test
    fun talkCopyIsBuiltFromTheResources() {
        val copy = talkCopy(context.resources)
        assertEquals((fixture.getValue("talk_safety") as JsonPrimitive).content, copy.talkSafety)
        assertEquals((fixture.getValue("talk_stage_minutes") as JsonPrimitive).int, copy.talkStageMinutes)
        assertEquals((fixture.getValue("talk_max_stages") as JsonPrimitive).int, copy.talkMaxStages)
    }

    @Test
    fun noSafetyXmlRemains() {
        assertFalse(File("src/main/res/values/safety.xml").exists())
    }
}
