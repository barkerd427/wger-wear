package io.github.barkerd427.wgerwear.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineParseTest {
    @Test fun routinesListParsesWithOffsetTimestamps() {
        val rows = parseRoutines(fixture("routines.json"))
        assertEquals(setOf(1L, 2L, 3L, 4L), rows.map { it.id }.toSet())
        val kg = rows.single { it.id == 2L }
        assertEquals("Coach week kg", kg.name)
        assertEquals(d("2026-10-26"), kg.start)
        assertEquals(d("2026-11-08"), kg.end)
        assertEquals(false, kg.isTemplate)
        // created carries the server's -04:00 offset; it must land on the right instant
        assertEquals(t("2026-10-26T06:34:35.090470Z"), kg.created)
    }

    @Test fun gymSequenceParsesAndCollapsesPerSetEntries() {
        val days = parseDateSequenceGym(fixture("date-sequence-gym.json"), 2)
        assertEquals(14, days.size)
        val push = days.first()
        assertEquals(d("2026-10-26"), push.date)
        assertEquals(1, push.iteration)
        assertEquals("Push A", push.label)
        assertEquals(2L, push.routineId)
        assertEquals(false, push.isRest)
        // the API repeats a slot entry once per set; the plan carries one entry with sets = 4
        assertEquals(2, push.entries.size)
        val bench = push.entries[0]
        assertEquals(1L, bench.slotEntryId)
        assertEquals(73L, bench.exerciseId)
        assertEquals(4, bench.sets)
        assertEquals(0, bench.order)
        assertEquals("normal", bench.type)
        assertEquals("Pause on chest", bench.comment)
        assertEquals(SetTarget(8.0, 1, 60.0, 65.0, 1, 2.0, 120), bench.target)
        assertEquals(1, push.entries[1].order)
    }

    @Test fun restDayFromFixture() {
        val days = parseDateSequenceGym(fixture("date-sequence-gym.json"), 2)
        val rest = days.single { it.date == d("2026-10-29") }
        assertTrue(rest.isRest)
        assertTrue(rest.entries.isEmpty())
        assertEquals("Rest", rest.label)
    }

    @Test fun cardioEntriesUseMinutesUnitAndNullWeight() {
        val days = parseDateSequenceGym(fixture("date-sequence-gym.json"), 2)
        val z2 = days.single { it.date == d("2026-10-27") }
        assertEquals("Zone 2", z2.label)
        val e = z2.entries.single()
        assertEquals(4, e.target.repsUnit)
        assertEquals(45.0, e.target.reps!!, 0.0)
        assertNull(e.target.weight)
        assertNull(e.target.rir)
        assertNull(e.target.restS)
    }

    @Test fun lbFixtureCarriesTheUnit() {
        val bench = parseDateSequenceGym(fixture("date-sequence-gym-lb.json"), 3).first().entries.first()
        assertEquals(2, bench.target.weightUnit)
        assertEquals(130.0, bench.target.weight!!, 0.0)
        assertEquals(145.0, bench.target.maxWeight!!, 0.0)
    }

    @Test fun nullableFieldsParse() {
        val days = parseDateSequenceGym(fixture("date-sequence-gym-nulls.json"), 4)
        assertEquals(14, days.size)
        val bare = days.first().entries.single()
        assertEquals(3, bare.sets)
        assertEquals(SetTarget(null, null, null, null, null, null, null), bare.target)
        // fit_in_week padding: no day, no label
        val pad = days[1]
        assertNull(pad.dayId)
        assertTrue(pad.isRest)
        assertEquals("", pad.label)
        assertTrue(pad.entries.isEmpty())
    }

    @Test fun numbersMayArriveAsJsonNumbersOrStringsAndUnknownKeysAreIgnored() {
        val json = """[{"iteration":2,"date":"2026-11-02","label":"Custom","surprise":1,"day":{"id":9,"name":"X","is_rest":false,"description":"d"},
          "slots":[{"sets":[{"slot_entry_id":5,"exercise":7,"sets":1,"weight":62.5,"max_weight":"70","weight_unit":1,
          "repetitions":"5","repetitions_unit":1,"rir":1.5,"rest":90,"type":"warmup","comment":null,"new":true}]}]}]"""
        val p = parseDateSequenceGym(json, 1).single()
        assertEquals("Custom", p.label)
        val e = p.entries.single()
        assertEquals(SetTarget(5.0, 1, 62.5, 70.0, 1, 1.5, 90), e.target)
        assertEquals("warmup", e.type)
        assertEquals("", e.comment)
    }

    @Test fun exerciseNameComesFromTheEnglishTranslation() {
        assertEquals("Bench Press", parseExerciseName(fixture("exerciseinfo-bench.json")))
        assertEquals("Walking", parseExerciseName(fixture("exerciseinfo-walking.json")))
        assertNull(parseExerciseName("""{"translations":[]}"""))
    }

    @Test fun differingSetsOfOneEntryKeepLowestCapAndWeight() {
        fun set(w: String?, cap: String?) = """{"slot_entry_id":5,"exercise":7,"sets":1,"weight":${w?.let { "\"$it\"" }},"max_weight":${cap?.let { "\"$it\"" }},"weight_unit":1,"repetitions":"5","repetitions_unit":1,"type":"normal"}"""
        val json = """[{"iteration":1,"date":"2026-11-02","label":null,"day":{"id":1,"name":"X","is_rest":false},"slots":[
            {"sets":[${set("60", "70")},${set("62.5", "65")},${set(null, null)},${set("57.5", null)}]}]}]"""
        val e = parseDateSequenceGym(json, 1).single().entries.single()
        assertEquals(4, e.sets)
        assertEquals(57.5, e.target.weight!!, 0.0)
        assertEquals(65.0, e.target.maxWeight!!, 0.0)
    }

    @Test fun malformedRowsAreSkippedNotFatal() {
        val routines = """{"results":[{"id":1,"name":"ok","description":"","start":"2026-10-26","end":"2026-11-08","created":"2026-10-25T10:00:00Z"},
            {"id":2,"start":"not-a-date","end":"2026-11-08","created":"2026-10-25T10:00:00Z"},{"id":3},"junk",
            {"id":4,"name":"ok2","start":"2026-10-26","end":"2026-11-08","created":"2026-10-25T10:00:00+00:00"}]}"""
        assertEquals(listOf(1L, 4L), parseRoutines(routines).map { it.id })
        assertEquals(3, parseRoutines(routines).skipped)
        assertEquals(0, parseRoutines(fixture("routines.json")).skipped)
        val seq = """[{"iteration":1,"date":"bad","label":"A","day":null,"slots":[]},"junk",
            {"iteration":1,"date":"2026-11-02","label":"B","day":null,"slots":[]},
            {"iteration":1,"date":"2026-11-03","label":"C","day":null,"slots":[{"sets":[{"slot_entry_id":"x"}]}]}]"""
        assertEquals(listOf("B", "C"), parseDateSequenceGym(seq, 1).map { it.label })
        assertEquals(2, parseDateSequenceGym(seq, 1).skipped)
        assertEquals(0, parseDateSequenceGym(fixture("date-sequence-gym.json"), 2).skipped)
    }

    @Test fun blankLabelFallsBackToDayName() {
        fun label(l: String) = parseDateSequenceGym(
            """[{"iteration":1,"date":"2026-11-02","label":$l,"day":{"id":1,"name":"Push A","is_rest":false},"slots":[]}]""", 1,
        ).single().label
        assertEquals("Push A", label("\"\""))
        assertEquals("Push A", label("\"   \""))
        assertEquals("Push A", label("null"))
        assertEquals("Custom", label("\"Custom\""))
    }

    @Test fun fixturesCarryNoUserNamesOrTokens() {
        val dir = java.io.File(object {}.javaClass.getResource("/fixtures/routines.json")!!.toURI()).parentFile
        val files = dir.listFiles { f -> f.extension == "json" }!!
        assertTrue(files.size >= 9)
        files.forEach {
            val s = it.readText()
            assertTrue(it.name, listOf("sistab2", "wgerjhn", "wampir5000", "watchtest", "eyJ", "barkerd427", "gmail").none(s::contains))
            assertTrue(it.name, !Regex("""[\w.]+@[\w-]+\.[a-z]{2,}""").containsMatchIn(s))
        }
    }
}
