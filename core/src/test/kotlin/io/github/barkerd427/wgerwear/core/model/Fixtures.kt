package io.github.barkerd427.wgerwear.core.model

import java.time.Instant
import java.time.LocalDate

internal fun fixture(name: String): String =
    object {}.javaClass.getResourceAsStream("/fixtures/$name")!!.readBytes().decodeToString()

internal fun d(s: String): LocalDate = LocalDate.parse(s)
internal fun t(s: String): Instant = Instant.parse(s)

internal fun row(
    id: Long,
    start: LocalDate = d("2026-10-26"),
    end: LocalDate = d("2026-11-08"),
    created: Instant = t("2026-10-25T10:00:00Z"),
    template: Boolean = false,
) = RoutineRow(id, "r$id", "", start, end, created, template)

internal fun target(
    reps: Double? = 8.0, repsUnit: Int? = 1, weight: Double? = null, maxWeight: Double? = null,
    unit: Int? = 1, rir: Double? = 2.0, restS: Int? = 120,
) = SetTarget(reps, repsUnit, weight, maxWeight, unit, rir, restS)

internal fun entry(
    weight: Double? = null, maxWeight: Double? = null, unit: Int? = 1,
    repsUnit: Int? = 1, id: Long = 1, exerciseId: Long = 1,
) = SlotEntryPlan(id, exerciseId, 0, "normal", 3, target(weight = weight, maxWeight = maxWeight, unit = unit, repsUnit = repsUnit), "")

internal fun day(label: String, vararg entries: SlotEntryPlan, rest: Boolean = false) =
    DayPlan(1, 1, 1, d("2026-10-26"), label, rest, "", entries.toList())
