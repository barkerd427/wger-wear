package io.github.barkerd427.wgerwear.session

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.session.SetEdit
import io.github.barkerd427.wgerwear.core.session.weightEditable

/** The edit screen's list. */
const val EDIT_SET_TAG = "edit-set"

const val SAVE = "Save"

/** "Edit set 3": the title of set [n]'s edit. */
fun editTitle(n: Int) = "Edit set $n"

/** "edit-weight" | "edit-reps" | "edit-rir"; its children "<tag>-minus", "<tag>-value", "<tag>-plus". */
fun editAdjusterTag(f: Field): String = "edit-" + when (f) {
    Field.WEIGHT -> "weight"
    Field.REPS -> "reps"
    Field.RIR -> "rir"
}

/** What the edit screen asks of the session. */
class EditActions(
    val onAdjust: (Field, Int) -> Unit = { _, _ -> },
    val onSave: () -> Unit = {},
    val onCancel: () -> Unit = {},
)

/**
 * The edit of a logged set: its title, then the weight, reps and RIR of the row (not the page's values), each with
 * − and +, then Save. A weight the watch cannot write (no pound or kilogram row) has its − and + disabled; while the Save runs
 * every button is. The crown scrolls the list and never adjusts. Back is [EditBackHost]'s.
 */
@Composable
fun EditSetScreen(state: SessionState.EditSet, actions: EditActions) {
    val edit = state.edit
    val enabled = !edit.saving
    RoundList(Modifier.testTag(EDIT_SET_TAG), resetKey = edit.logId) {
        item { ListHeader { Text(editTitle(edit.setNumber), textAlign = TextAlign.Center) } }
        item { EditRow(Field.WEIGHT, weightText(edit), enabled && edit.weightEditable, actions) }
        item { EditRow(Field.REPS, "${edit.reps?.let(::fmt) ?: "–"} ${repsLabel(edit.original.repsUnit)}", enabled, actions) }
        item { EditRow(Field.RIR, "RIR ${edit.rir?.let(::fmt) ?: "–"}", enabled, actions) }
        item { Button(onClick = actions.onSave, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(SAVE) } }
    }
}

/** "140 lb" in the row's own unit; "–" without a weight (a row with no unit has none to name). */
private fun weightText(edit: SetEdit): String = edit.weight?.let { "${fmt(it)} ${weightLabel(edit.original.weightUnit)}" } ?: "–"

/** One −/value/+ row, in the page's adjuster style. */
@Composable
private fun EditRow(field: Field, value: String, enabled: Boolean, actions: EditActions) {
    val tag = editAdjusterTag(field)
    val tonal = ButtonDefaults.filledTonalButtonColors()
    Row(
        Modifier.fillMaxWidth().testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        CompactButton(
            onClick = { actions.onAdjust(field, -1) },
            enabled = enabled,
            modifier = Modifier.testTag("$tag-minus").semantics { contentDescription = adjustDescription(field, -1) },
            colors = tonal,
        ) { Text("−") }
        Box(Modifier.weight(1f).padding(horizontal = 2.dp), contentAlignment = Alignment.Center) {
            Text(
                value,
                modifier = Modifier.testTag("$tag-value").padding(horizontal = 8.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
        CompactButton(
            onClick = { actions.onAdjust(field, 1) },
            enabled = enabled,
            modifier = Modifier.testTag("$tag-plus").semantics { contentDescription = adjustDescription(field, 1) },
            colors = tonal,
        ) { Text("+") }
    }
}

/**
 * Back for the edit, owned where the session is shown (not by the edit screen, which a cancel removes at touch slop,
 * before the finger lifts). While [editing], a swipe right ([swipeBack]) calls [onCancel] once and takes the rest of
 * that drag; a system back does the same. A back that comes late in the cancelling swipe (the window's own
 * swipe-to-dismiss) is swallowed: the swipe arms the host until the next finger down. A back-press does not arm it,
 * and an edit that ends any other way (Save, a deleted row, Finish) leaves back to the activity. While [saving]
 * nothing cancels; back is swallowed.
 */
@Composable
fun EditBackHost(editing: Boolean, saving: Boolean = false, onCancel: () -> Unit, content: @Composable () -> Unit) {
    val latestEditing by rememberUpdatedState(editing)
    val latestSaving by rememberUpdatedState(saving)
    val latestCancel by rememberUpdatedState(onCancel)
    var armed by remember { mutableStateOf(false) }
    BackHandler(enabled = editing || armed) {
        if (latestEditing && !latestSaving) latestCancel()
    }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    armed = false
                }
            }
            .pointerInput(Unit) {
                swipeBack({ true }) {
                    if (latestEditing && !latestSaving) {
                        {
                            armed = true
                            latestCancel()
                        }
                    } else {
                        null
                    }
                }
            },
    ) { content() }
}
