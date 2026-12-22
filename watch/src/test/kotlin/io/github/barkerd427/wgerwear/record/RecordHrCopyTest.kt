package io.github.barkerd427.wgerwear.record

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.barkerd427.wgerwear.R
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The talk-test mode's copy (Task 10, decision 13): the stage clock's length is the published
 * talk-test parameter (`talk_test_protocol.stage_minutes`, exported as `talk_stage_minutes` in
 * family-assistant's `watch_copy.json`, copied verbatim to `src/test/resources`), the Stop screen shows
 * the chat's `talk_safety`, and no "keep going" wording exists anywhere in the app's strings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RecordHrCopyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fixture = Json.parseToJsonElement(
        javaClass.getResourceAsStream("/watch_copy.json")!!.readBytes().decodeToString(),
    ).jsonObject

    @Test
    fun stageClockUsesThePublishedStageMinutes() {
        val published = fixture.getValue("talk_stage_minutes").jsonPrimitive.int
        assertEquals(3, published)
        assertEquals(published, context.resources.getInteger(R.integer.talk_stage_minutes))
        assertEquals("the recorder's stage clock", published, talkCopy(context.resources).talkStageMinutes)
    }

    /** Fix M1 + W-18: the recording's cap uses `talk_max_stages`, exported by family-assistant's watch_copy. */
    @Test
    fun maxStagesIsTheExportedParameter() {
        val published = fixture.getValue("talk_max_stages").jsonPrimitive.int
        assertEquals(8, published)
        assertEquals(published, context.resources.getInteger(R.integer.talk_max_stages))
        assertEquals("the recorder's cap", published, talkCopy(context.resources).talkMaxStages)
        assertEquals("no private copy of the protocol any more", null, javaClass.getResourceAsStream("/talk_test_protocol.toml"))
    }

    @Test
    fun stopShowsTheChatsTalkSafetyText() {
        assertEquals(fixture.getValue("talk_safety").jsonPrimitive.content, talkCopy(context.resources).talkSafety)
    }

    @Test
    fun theScreenTellsToAnswerInChat() {
        assertEquals("Answer the assistant in chat after each stage", context.getString(R.string.record_answer_in_chat))
        assertEquals("Record heart rate (talk test)", context.getString(R.string.record_menu))
        assertEquals("Stop", context.getString(R.string.record_stop))
    }

    @Test
    fun noKeepGoingStringInResources() {
        // Every string resource the app resolves (R.string, all values), then every resource XML and
        // Kotlin source file, case-insensitively.
        val resolved = R.string::class.java.fields.map { context.getString(it.getInt(null)) }
        assertTrue("found the app's strings", resolved.any { it == "Answer the assistant in chat after each stage" })
        val offending = resolved.filter { it.contains("keep going", ignoreCase = true) }
        assertEquals(emptyList<String>(), offending)
        val files = listOf(File("src/main/res"), File("src/main/kotlin")).flatMap { root -> root.walkTopDown().filter { it.isFile }.toList() }
        assertTrue("scanned the sources", files.size > 10)
        val inFiles = files.filter { f -> f.extension in setOf("xml", "kt") && f.readText().contains("keep going", ignoreCase = true) }
        assertEquals(emptyList<File>(), inFiles)
    }
}
