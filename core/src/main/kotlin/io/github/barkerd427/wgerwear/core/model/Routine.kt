package io.github.barkerd427.wgerwear.core.model

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

data class RoutineRow(
    val id: Long,
    val name: String,
    val description: String,
    val start: LocalDate,
    val end: LocalDate,
    val created: Instant,
    val isTemplate: Boolean,
)

data class SetTarget(
    val reps: Double?,
    val repsUnit: Int?,
    val weight: Double?,
    val maxWeight: Double?,
    val weightUnit: Int?,
    val rir: Double?,
    val restS: Int?,
)

data class SlotEntryPlan(
    val slotEntryId: Long,
    val exerciseId: Long,
    val order: Int,
    val type: String,
    val sets: Int,
    val target: SetTarget,
    val comment: String,
)

data class DayPlan(
    val routineId: Long,
    val dayId: Long?,
    val iteration: Int,
    val date: LocalDate,
    val label: String,
    val isRest: Boolean,
    val description: String,
    val entries: List<SlotEntryPlan>,
)

/** Parsed rows plus how many malformed rows were skipped. Behaves as the list of rows. */
class Parsed<T>(val rows: List<T>, val skipped: Int) : List<T> by rows {
    override fun toString() = "Parsed(rows=$rows, skipped=$skipped)"
}

private fun <T> parseRows(items: List<JsonElement>, parse: (JsonElement) -> T?): Parsed<T> {
    val rows = items.mapNotNull { runCatching { parse(it) }.getOrNull() }
    return Parsed(rows, items.size - rows.size)
}

private val json = Json { ignoreUnknownKeys = true }

// wger sends decimals as strings ("60") or numbers; every optional field may be null or absent.
private fun JsonElement?.prim(): JsonPrimitive? = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }
private fun JsonElement?.dbl(): Double? = prim()?.content?.toDoubleOrNull()
private fun JsonElement?.lng(): Long? = prim()?.content?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() }
private fun JsonElement?.int(): Int? = lng()?.toInt()
private fun JsonElement?.str(): String? = prim()?.content
private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.arr(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())

fun parseRoutines(listJson: String): Parsed<RoutineRow> {
    val root = json.parseToJsonElement(listJson)
    val results = if (root is JsonObject) root["results"].arr() else root.jsonArray
    return parseRows(results, ::parseRoutineRow)
}

private fun parseRoutineRow(e: JsonElement): RoutineRow? {
    val o = e.obj() ?: return null
    return RoutineRow(
        id = o["id"].lng() ?: return null,
        name = o["name"].str() ?: "",
        description = o["description"].str() ?: "",
        start = LocalDate.parse(o["start"].str() ?: return null),
        end = LocalDate.parse(o["end"].str() ?: return null),
        created = OffsetDateTime.parse(o["created"].str() ?: return null).toInstant(),
        isTemplate = o["is_template"].prim()?.booleanOrNull ?: false,
    )
}

/**
 * wger's gym-mode sequence repeats a slot entry once per set (each with `sets: 1`), so entries are
 * collapsed by `slot_entry_id` and their `sets` summed. The first occurrence supplies the target, except weight and cap keep the lowest non-null value.
 */
fun parseDateSequenceGym(json: String, routineId: Long): Parsed<DayPlan> =
    parseRows(Json.parseToJsonElement(json).jsonArray) { parseDayPlan(it, routineId) }

private fun lowest(a: Double?, b: Double?): Double? = if (a == null) b else if (b == null) a else minOf(a, b)

private fun parseDayPlan(e: JsonElement, routineId: Long): DayPlan? {
    val o = e.obj() ?: return null
    val day = o["day"].obj()
    val label = o["label"].str()?.takeUnless { it.isBlank() } ?: day?.get("name").str() ?: ""
    val entries = LinkedHashMap<Long, SlotEntryPlan>()
    for (slot in o["slots"].arr()) {
        for (s in slot.obj()?.get("sets").arr()) {
            val so = s.obj() ?: continue
            val id = so["slot_entry_id"].lng() ?: continue
            val n = so["sets"].int() ?: 1
            val prev = entries[id]
            val cur = parseTarget(so)
            // If the repeats of one entry disagree, keep the safest values: lowest cap, lowest weight.
            entries[id] = prev?.copy(
                sets = prev.sets + n,
                target = prev.target.copy(
                    weight = lowest(prev.target.weight, cur.weight),
                    maxWeight = lowest(prev.target.maxWeight, cur.maxWeight),
                ),
            ) ?: SlotEntryPlan(
                slotEntryId = id,
                exerciseId = so["exercise"].lng() ?: 0,
                order = entries.size,
                type = so["type"].str() ?: "normal",
                sets = n,
                target = cur,
                comment = so["comment"].str() ?: "",
            )
        }
    }
    return DayPlan(
        routineId = routineId,
        dayId = day?.get("id").lng(),
        iteration = o["iteration"].int() ?: 1,
        date = LocalDate.parse(o["date"].str() ?: return null),
        label = label,
        isRest = day == null || day["is_rest"].prim()?.booleanOrNull == true,
        description = day?.get("description").str() ?: "",
        entries = entries.values.toList(),
    )
}

private fun parseTarget(so: JsonObject) = SetTarget(
    reps = so["repetitions"].dbl(),
    repsUnit = so["repetitions_unit"].int(),
    weight = so["weight"].dbl(),
    maxWeight = so["max_weight"].dbl(),
    weightUnit = so["weight_unit"].int(),
    rir = so["rir"].dbl(),
    restS = so["rest"].dbl()?.toInt(),
)

/** English (language id 2) translation name from an `exerciseinfo/<id>/` response. */
fun parseExerciseName(exerciseInfoJson: String, languageId: Int = 2): String? =
    Json.parseToJsonElement(exerciseInfoJson).obj()?.get("translations").arr()
        .mapNotNull { it.obj() }
        .firstOrNull { it["language"].int() == languageId }
        ?.get("name").str()
