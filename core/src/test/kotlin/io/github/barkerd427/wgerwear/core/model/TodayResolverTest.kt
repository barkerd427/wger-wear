package io.github.barkerd427.wgerwear.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayResolverTest {
    private val plan by lazy { parseDateSequenceGym(fixture("date-sequence-gym.json"), 2) }
    private val rows = listOf(row(2))
    private val now = t("2026-10-28T12:00:00Z")

    @Test fun newestRoutineWinsAndEndedRoutineNeverShown() {
        val old = row(1, start = d("2026-11-02"), end = d("2026-11-03"), created = t("2026-11-01T13:00:00Z"))
        val rev = row(2, start = d("2026-11-04"), end = d("2026-11-08"), created = t("2026-11-04T10:05:00Z"))
        assertEquals(2L, currentRoutine(listOf(old, rev), d("2026-11-04"))!!.id)
        assertNull(currentRoutine(listOf(old), d("2026-11-04")))
    }

    @Test fun startDescThenCreatedDescAndTemplatesSkipped() {
        val a = row(1, start = d("2026-10-20"), created = t("2026-10-20T00:00:00Z"))
        val b = row(2, start = d("2026-10-26"), created = t("2026-10-25T00:00:00Z"))
        val c = row(3, start = d("2026-10-26"), created = t("2026-10-25T01:00:00Z"))
        val tpl = row(4, start = d("2026-10-27"), created = t("2026-10-26T00:00:00Z"), template = true)
        assertEquals(3L, currentRoutine(listOf(a, b, c, tpl), d("2026-10-28"))!!.id)
        assertNull(currentRoutine(listOf(a, b, c), d("2026-10-19")))
        assertEquals(2L, currentRoutine(listOf(a, b), d("2026-10-28"))!!.id)
        assertEquals(1L, currentRoutine(listOf(a, b), d("2026-10-25"))!!.id)
    }

    @Test fun workoutForTodayFromFreshCache() {
        val r = resolveToday(rows, mapOf(2L to plan), d("2026-10-28"), t("2026-10-28T11:30:00Z"), now)
        r as Today.Workout
        assertEquals("Pull A", r.day.label)
        assertEquals(false, r.stale)
    }

    @Test fun staleCacheIsFlagged() {
        val at = { min: Long -> now.minusSeconds(min * 60) }
        assertEquals(true, (resolveToday(rows, mapOf(2L to plan), d("2026-10-28"), at(61), now) as Today.Workout).stale)
        assertEquals(false, (resolveToday(rows, mapOf(2L to plan), d("2026-10-28"), at(60), now) as Today.Workout).stale)
        assertEquals(true, (resolveToday(rows, mapOf(2L to plan), d("2026-10-28"), null, now) as Today.Workout).stale)
    }

    @Test fun planStaleFollowsTheOneHourRule() {
        val at = { min: Long -> now.minusSeconds(min * 60) }
        assertTrue(resolveToday(rows, mapOf(2L to plan), d("2026-10-28"), at(61), now).planStale())
        assertEquals(false, resolveToday(rows, mapOf(2L to plan), d("2026-10-28"), at(59), now).planStale())
        assertTrue(resolveToday(rows, mapOf(2L to plan), d("2026-10-29"), at(61), now).planStale())
        assertEquals(false, resolveToday(rows, mapOf(2L to plan), d("2026-10-29"), at(59), now).planStale())
        assertEquals(false, Today.NoPlan().planStale())
        assertEquals(false, Today.NoPlan(partlyUnreadable = true).planStale())
    }

    @Test fun restDayFromFixture() {
        val r = resolveToday(rows, mapOf(2L to plan), d("2026-10-29"), now, now)
        assertEquals(Today.Rest(false), r)
        assertEquals(Today.Rest(true), resolveToday(rows, mapOf(2L to plan), d("2026-10-29"), null, now))
    }

    @Test fun dstSundayResolvesToSundayEntry() {
        // 2026-11-01 is the US fall-back Sunday (25 hour day); resolution is by LocalDate, not elapsed hours
        val sun = plan.single { it.date == d("2026-11-01") }
        assertTrue(sun.isRest)
        assertEquals(Today.Rest(false), resolveToday(rows, mapOf(2L to plan), d("2026-11-01"), now, now))
        assertEquals("Push A", (resolveToday(rows, mapOf(2L to plan), d("2026-11-02"), now, now) as Today.Workout).day.label)
    }

    @Test fun workoutOnTheDstSundayResolves() {
        val json = """[{"iteration":1,"date":"2026-11-01","label":null,"day":{"id":7,"name":"Long Z2","is_rest":false},"slots":[
            {"sets":[{"slot_entry_id":1,"exercise":1104,"sets":1,"repetitions":"60","repetitions_unit":4}]}]}]"""
        val sunday = parseDateSequenceGym(json, 2)
        val r = resolveToday(rows, mapOf(2L to sunday), d("2026-11-01"), now, now) as Today.Workout
        assertEquals("Long Z2", r.day.label)
        assertEquals(d("2026-11-01"), r.day.date)
    }

    @Test fun skippedRowsMakeNoPlanPartlyUnreadableButNeverHideAFoundDay() {
        val unreadable = Today.NoPlan(partlyUnreadable = true)
        assertEquals(unreadable, resolveToday(emptyList(), emptyMap(), d("2026-10-28"), now, now, skipped = 1))
        assertEquals(unreadable, resolveToday(rows, mapOf(2L to plan), d("2026-11-09"), now, now, skipped = 2))
        assertEquals(Today.NoPlan(), resolveToday(rows, mapOf(2L to plan), d("2026-11-09"), now, now, skipped = 0))
        assertEquals(Today.Rest(false), resolveToday(rows, mapOf(2L to plan), d("2026-10-29"), now, now, skipped = 1))
    }

    @Test fun noPlanCases() {
        assertEquals(Today.NoPlan(), resolveToday(emptyList(), emptyMap(), d("2026-10-28"), now, now))
        // routine chosen but its plan was never cached
        assertEquals(Today.NoPlan(), resolveToday(rows, emptyMap(), d("2026-10-28"), now, now))
        // plan has no entry for the date
        assertEquals(Today.NoPlan(), resolveToday(rows, mapOf(2L to plan), d("2026-11-09"), now, now))
        // ended routine is never used, even when cached
        assertEquals(Today.NoPlan(), resolveToday(listOf(row(2, end = d("2026-10-27"))), mapOf(2L to plan), d("2026-10-28"), now, now))
    }
}
