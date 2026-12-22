package io.github.barkerd427.wgerwear.session

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.clipping.DEVICE_FRAME_TAG
import io.github.barkerd427.wgerwear.clipping.DeviceFrame
import io.github.barkerd427.wgerwear.clipping.LARGEST_FONT_SCALE
import io.github.barkerd427.wgerwear.clipping.SMALL_ROUND
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.editAdjusted
import io.github.barkerd427.wgerwear.core.session.editSaving
import io.github.barkerd427.wgerwear.core.session.openEdit
import io.github.barkerd427.wgerwear.core.session.startWorkout
import io.github.barkerd427.wgerwear.core.sync.LogRow
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The edit screen of a logged set (Task 5): its rows, its buttons, the crown, and back owned by [EditBackHost]. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class EditSetScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val adjusts = mutableListOf<Pair<Field, Int>>()
    private var saves = 0
    private var cancels = 0
    private val actions = EditActions(onAdjust = { f, n -> adjusts += f to n }, onSave = { saves++ }, onCancel = { cancels++ })

    /** Set 1 of page 1 (Seated cable row, 12 × 90 lb, RIR 2) open for editing. */
    private fun opened(): Workout = workout(3, 2, 0, current = 1).openEdit(1, "log-4")

    private fun state(w: Workout = opened()): SessionState.EditSet {
        assertNotNull("the edit opened", w.edit)
        return SessionState.EditSet(w)
    }

    /** Tall enough for every row of the list to be composed. */
    private val tall = DpSize(192.dp, 600.dp)

    private fun showTall(s: SessionState.EditSet) = compose.setContent { DeviceFrame(tall, 1f) { EditSetScreen(s, actions) } }

    private fun minus(f: Field) = compose.onNodeWithTag("${editAdjusterTag(f)}-minus")

    private fun plus(f: Field) = compose.onNodeWithTag("${editAdjusterTag(f)}-plus")

    private fun valueOf(f: Field) = compose.onNodeWithTag("${editAdjusterTag(f)}-value", useUnmergedTree = true)

    private val save get() = compose.onNode(hasText(SAVE) and hasClickAction())

    @Test
    fun theEditScreenShowsTheSetAndItsValues() {
        showTall(state())
        val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag(EDIT_SET_TAG)), useUnmergedTree = true).fetchSemanticsNodes()
            .mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }?.let { it to n.boundsInRoot.top } }
            .sortedBy { it.second }
            .map { it.first }
        val expected = listOf("Edit set 1", "90 lb", "12 reps", "RIR 2", SAVE)
        assertEquals(expected, texts.filter { it in expected })
    }

    @Test
    fun theScreenShowsTheRowNotThePage() {
        val row = LogRow("row", 2, 1002, 7.0, 150.0, 4.0, Instant.EPOCH.plusSeconds(99), weightUnit = 2, repsUnit = 1)
        val w = startWorkout(FIXTURE_DAY, fixtureLogs(3, 0, 0) + row).copy(current = 1)
        val adjusted = w.copy(pages = w.pages.toMutableList().also { it[1] = it[1].copy(reps = 12.0, weight = 130.0) })
        showTall(state(adjusted.openEdit(1, "row")))
        valueOf(Field.WEIGHT).assertTextEquals("150 lb")
        valueOf(Field.REPS).assertTextEquals("7 reps")
        valueOf(Field.RIR).assertTextEquals("RIR 4")
    }

    @Test
    fun plusStepsAKgRowByTwoAndAHalf() {
        val kgDay = FIXTURE_DAY.copy(entries = FIXTURE_DAY.entries.map { it.copy(target = it.target.copy(weightUnit = 1)) })
        val row = phoneKgRow().copy(weight = 102.5, repsUnit = 1)
        var w by mutableStateOf(startWorkout(kgDay, fixtureLogs(3, 0, 0) + row).copy(current = 1).openEdit(1, row.id))
        compose.setContent {
            DeviceFrame(tall, 1f) { EditSetScreen(state(w), EditActions(onAdjust = { f, n -> w = w.editAdjusted(f, n) })) }
        }
        valueOf(Field.WEIGHT).assertTextEquals("102.5 kg")
        plus(Field.WEIGHT).performClick()
        compose.waitForIdle()
        valueOf(Field.WEIGHT).assertTextEquals("105 kg")
    }

    @Test
    fun buttonsAreDisabledWhileSaving() {
        showTall(state(opened().editSaving()))
        for (f in Field.entries) {
            minus(f).assertIsNotEnabled()
            plus(f).assertIsNotEnabled()
        }
        save.assertIsNotEnabled()
    }

    @Test
    fun aUnitlessRowsWeightButtonsAreDisabled() {
        val row = LogRow("bare", 2, 1002, 12.0, null, 2.0, Instant.EPOCH.plusSeconds(99), weightUnit = null, repsUnit = 1)
        showTall(state(startWorkout(FIXTURE_DAY, fixtureLogs(3, 0, 0) + row).copy(current = 1).openEdit(1, "bare")))
        minus(Field.WEIGHT).assertIsNotEnabled()
        plus(Field.WEIGHT).assertIsNotEnabled()
        valueOf(Field.WEIGHT).assertTextEquals("–")
    }

    @Test
    fun minusAndPlusAdjustEachField() {
        showTall(state())
        for (f in listOf(Field.WEIGHT, Field.REPS, Field.RIR)) {
            minus(f).assertContentDescriptionEquals(adjustDescription(f, -1)).performClick()
            plus(f).assertContentDescriptionEquals(adjustDescription(f, 1)).performClick()
        }
        compose.waitForIdle()
        assertEquals(listOf(Field.WEIGHT to -1, Field.WEIGHT to 1, Field.REPS to -1, Field.REPS to 1, Field.RIR to -1, Field.RIR to 1), adjusts)
    }

    @Test
    fun saveCallsOnSave() {
        showTall(state())
        save.performClick()
        compose.waitForIdle()
        assertEquals(1, saves)
        assertEquals(0, cancels)
    }

    // Back: the host owns it; a cancel removes the screen, as in the app.

    private var editing by mutableStateOf(true)
    private var saving by mutableStateOf(false)

    private fun hostEdit() {
        compose.setContent {
            MaterialTheme {
                AppScaffold {
                    EditBackHost(editing, saving = saving, onCancel = { cancels++; editing = false }) {
                        if (editing) EditSetScreen(state(if (saving) opened().editSaving() else opened()), actions) else Text("page")
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun aSwipeRightCancelsExactlyOnce() {
        hostEdit()
        compose.onNodeWithTag(EDIT_SET_TAG).performTouchInput { swipeRight() }
        compose.waitForIdle()
        back()
        assertEquals(1, cancels)
        compose.onNodeWithText("page").assertIsDisplayed()
        assertFalse("the activity stays", compose.activity.isFinishing)
    }

    @Test
    fun aBackLateInTheSameGestureIsSwallowed() {
        hostEdit()
        compose.onRoot().performTouchInput {
            down(center)
            moveBy(Offset(viewConfiguration.touchSlop * 4, 0f))
            moveBy(Offset(viewConfiguration.touchSlop * 4, 0f))
        }
        compose.waitForIdle()
        assertEquals("the cancel fired at touch slop", 1, cancels)
        compose.onNodeWithText("page").assertIsDisplayed()
        back()
        compose.onRoot().performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(1, cancels)
        assertFalse("a late back never finishes the activity", compose.activity.isFinishing)
    }

    @Test
    fun aSystemBackCancelsExactlyOnce() {
        hostEdit()
        back()
        assertEquals(1, cancels)
        compose.onNodeWithText("page").assertIsDisplayed()
        assertFalse(compose.activity.isFinishing)
        back()
        assertEquals("a back-press does not arm the host", 1, cancels)
        assertTrue("the second back reaches the activity", compose.activity.isFinishing)
    }

    @Test
    fun aBackWhileSavingDoesNotCancel() {
        saving = true
        hostEdit()
        back()
        assertEquals(0, cancels)
        assertFalse(compose.activity.isFinishing)
    }

    @Test
    fun anEditClosedElsewhereLeavesBackToTheActivity() {
        hostEdit()
        editing = false // as a deleted row closes it
        compose.waitForIdle()
        back()
        assertEquals(0, cancels)
        assertTrue(compose.activity.isFinishing)
    }

    private val toEnd = { compose.onNodeWithTag(EDIT_SET_TAG).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) } }

    @Test
    fun everyButtonIsATouchTarget() {
        var scale by mutableStateOf(1f)
        val s = state()
        compose.setContent { DeviceFrame(SMALL_ROUND, scale) { EditSetScreen(s, actions) } }
        val checked = mutableSetOf<String>()
        for (sc in listOf(1f, LARGEST_FONT_SCALE)) {
            scale = sc
            compose.waitForIdle()
            compose.onNodeWithTag(EDIT_SET_TAG).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -100_000f) }
            compose.waitForIdle()
            for (position in listOf("top", "end")) {
                if (position == "end") {
                    toEnd()
                    compose.waitForIdle()
                }
                for (n in compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()) {
                    val b = n.touchBoundsInRoot
                    val name = n.config.getOrNull(SemanticsProperties.TestTag)
                        ?: n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
                        ?: n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
                    assertTrue("$name at x$sc ($position): $b", b.height >= 44f && b.width >= 44f)
                    checked += name
                }
            }
        }
        assertTrue("Save was checked: $checked", checked.any { SAVE in it })
    }

    @Test
    fun theCrownScrollsTheEditScreen() {
        val s = state()
        compose.setContent { DeviceFrame(SMALL_ROUND, LARGEST_FONT_SCALE) { EditSetScreen(s, actions) } }
        val frame = compose.onNodeWithTag(DEVICE_FRAME_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        fun onScreen(r: Rect) = r.width > 0f && r.height > 0f && r.bottom > frame.top && r.top < frame.bottom
        assertTrue(
            "Save is below the screen at first",
            compose.onAllNodesWithText(SAVE).fetchSemanticsNodes().none { onScreen(it.boundsInRoot) },
        )
        val title = compose.onNodeWithText(editTitle(1)).assertIsDisplayed()
        val before = title.fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag(EDIT_SET_TAG).performRotaryScrollInput { rotateToScrollVertically(6 * CROWN_DETENT_PX) }
        compose.waitForIdle()
        save.assertIsDisplayed()
        val after = compose.onAllNodesWithText(editTitle(1)).fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.top
        assertTrue("the list scrolled: the title's top $before -> $after", after == null || after < before)
        assertEquals("the crown never adjusts", emptyList<Pair<Field, Int>>(), adjusts)
    }
}
