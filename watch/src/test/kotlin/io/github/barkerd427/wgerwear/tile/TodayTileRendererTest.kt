package io.github.barkerd427.wgerwear.tile

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.model.Today
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The tile's model per state (Task 10 table), the refresh rule, and the ProtoLayout it renders to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TodayTileRendererTest {
    private val target = SetTarget(8.0, 1, 60.0, null, 1, 2.0, 120)
    private fun entry(id: Long) = SlotEntryPlan(id, 70 + id, 0, "normal", 3, target, "")
    private fun day(n: Int) = DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push A", false, "", (1..n).map { entry(it.toLong()) })

    @Test
    fun workoutShowsLabelFirstExerciseAndStart() {
        assertEquals(
            TileModel("Push A", "Bench press", TileButton.START),
            tileModel(Today.Workout(day(3), stale = false), done = false, signedIn = true, firstExercise = "Bench press"),
        )
    }

    @Test
    fun workoutWithoutANameCountsExercises() {
        assertEquals(TileModel("Push A", "3 exercises", TileButton.START), tileModel(Today.Workout(day(3), false), false, true))
        assertEquals(TileModel("Push A", "1 exercise", TileButton.START), tileModel(Today.Workout(day(1), false), false, true))
    }

    @Test
    fun staleWorkoutSaysItMayHaveChanged() {
        assertEquals(
            TileModel("Push A", "Bench press · may have changed", TileButton.START),
            tileModel(Today.Workout(day(3), stale = true), done = false, signedIn = true, firstExercise = "Bench press"),
        )
    }

    @Test
    fun restDay() {
        assertEquals(TileModel("Rest day", null, null), tileModel(Today.Rest(stale = false), done = false, signedIn = true))
    }

    @Test
    fun doneDay() {
        assertEquals(TileModel("Push A ✓", null, TileButton.OPEN), tileModel(Today.Workout(day(3), false), done = true, signedIn = true, firstExercise = "Bench press"))
    }

    @Test
    fun noPlan() {
        assertEquals(TileModel("No plan", null, TileButton.OPEN), tileModel(Today.NoPlan(), done = false, signedIn = true))
        assertEquals(TileModel("No plan", null, TileButton.OPEN), tileModel(Today.NoPlan(partlyUnreadable = true), done = false, signedIn = true))
    }

    @Test
    fun signedOutShowsNothingOfThePlan() {
        for (t in listOf(Today.Workout(day(3), false), Today.Rest(false), Today.NoPlan())) {
            assertEquals(TileModel("Sign in", null, TileButton.OPEN), tileModel(t, done = false, signedIn = false, firstExercise = "Bench press"))
        }
    }

    @Test
    fun aCacheOlderThanAnHourAsksForASync() {
        val now = Instant.parse("2026-11-01T12:00:00Z")
        assertTrue(needsRoutineRefresh(null, now))
        assertFalse(needsRoutineRefresh(now.minus(Duration.ofMinutes(59)), now))
        assertFalse(needsRoutineRefresh(now.minus(Duration.ofHours(1)), now))
        assertTrue(needsRoutineRefresh(now.minus(Duration.ofMinutes(61)), now))
    }

    /** Fix M5: a tile request enqueues the one-shot sync at most once per 15 minutes. */
    @Test
    fun tileSyncIsThrottled() {
        val now = Instant.parse("2026-11-01T12:00:00Z")
        val old = now.minus(Duration.ofHours(2))
        assertTrue("first time", shouldEnqueueTileSync(old, lastEnqueuedAt = null, now = now))
        assertTrue("no routine cache yet", shouldEnqueueTileSync(null, null, now))
        assertFalse("fresh cache", shouldEnqueueTileSync(now.minusSeconds(60), null, now))
        assertFalse("enqueued 14 min ago", shouldEnqueueTileSync(null, now.minus(Duration.ofMinutes(14)), now))
        assertTrue("enqueued 15 min ago", shouldEnqueueTileSync(null, now.minus(Duration.ofMinutes(15)), now))
        assertTrue("a clock set back never blocks it", shouldEnqueueTileSync(null, now.plus(Duration.ofHours(1)), now))
    }

    @Test
    fun aPendingUploadKicksEvenWithAFreshPlan() {
        val now = Instant.parse("2026-11-01T12:00:00Z")
        assertTrue(shouldEnqueueTileSync(now.minus(Duration.ofMinutes(5)), lastEnqueuedAt = null, now = now, pending = true))
    }

    @Test
    fun aPendingUploadKicksOnEveryView() {
        val now = Instant.parse("2026-11-01T12:00:00Z")
        val fresh = now.minus(Duration.ofMinutes(5))
        assertTrue(shouldEnqueueTileSync(fresh, lastEnqueuedAt = now.minusSeconds(5), now = now, pending = true))
        assertTrue(shouldEnqueueTileSync(fresh, lastEnqueuedAt = now.minus(Duration.ofMinutes(5)), now = now, pending = true))
    }

    @Test
    fun nothingPendingKeepsTheOldRule() {
        val now = Instant.parse("2026-11-01T12:00:00Z")
        val old = now.minus(Duration.ofHours(2))
        assertTrue(shouldEnqueueTileSync(old, null, now, pending = false))
        assertTrue(shouldEnqueueTileSync(null, null, now, pending = false))
        assertFalse(shouldEnqueueTileSync(now.minusSeconds(60), null, now, pending = false))
        assertFalse(shouldEnqueueTileSync(null, now.minus(Duration.ofMinutes(14)), now, pending = false))
        assertTrue(shouldEnqueueTileSync(null, now.minus(Duration.ofMinutes(15)), now, pending = false))
        assertTrue(shouldEnqueueTileSync(null, now.plus(Duration.ofHours(1)), now, pending = false))
    }

    @Test
    fun startTodayOnlyFromAFreshTap() {
        assertTrue(startTodayRequested(startToday = true, flags = 0, restored = false))
        assertFalse("no extra", startTodayRequested(startToday = false, flags = 0, restored = false))
        assertFalse("recreated activity", startTodayRequested(startToday = true, flags = 0, restored = true))
        assertFalse(
            "relaunch from recents replays the intent",
            startTodayRequested(true, android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY, restored = false),
        )
    }

    // ---- the rendered tile ---------------------------------------------------------------------

    private fun walk(e: LayoutElementBuilders.LayoutElement, out: MutableList<LayoutElementBuilders.LayoutElement>) {
        out += e
        when (e) {
            is LayoutElementBuilders.Box -> e.contents.forEach { walk(it, out) }
            is LayoutElementBuilders.Column -> e.contents.forEach { walk(it, out) }
            is LayoutElementBuilders.Row -> e.contents.forEach { walk(it, out) }
        }
    }

    private fun elements(model: TileModel): List<LayoutElementBuilders.LayoutElement> {
        val tile = tileFor(model)
        assertEquals("freshness 30 min", Duration.ofMinutes(30).toMillis(), tile.freshnessIntervalMillis)
        val root = tile.tileTimeline!!.timelineEntries.single().layout!!.root!!
        return mutableListOf<LayoutElementBuilders.LayoutElement>().also { walk(root, it) }
    }

    private fun texts(model: TileModel) = elements(model).filterIsInstance<LayoutElementBuilders.Text>().map { it.text!!.value }

    private fun modifiers(e: LayoutElementBuilders.LayoutElement): ModifiersBuilders.Modifiers? = when (e) {
        is LayoutElementBuilders.Box -> e.modifiers
        is LayoutElementBuilders.Column -> e.modifiers
        is LayoutElementBuilders.Row -> e.modifiers
        is LayoutElementBuilders.Text -> e.modifiers
        else -> null
    }

    private fun launches(model: TileModel): List<ActionBuilders.AndroidActivity> = elements(model)
        .mapNotNull { modifiers(it)?.clickable?.onClick as? ActionBuilders.LaunchAction }
        .map { it.androidActivity!! }

    @Test
    fun startOpensTheAppWithStartToday() {
        val model = TileModel("Push A", "Bench press", TileButton.START)
        assertEquals(listOf("Push A", "Bench press", "Start"), texts(model))
        val a = launches(model).single()
        assertEquals("io.github.barkerd427.wgerwear.MainActivity", a.className)
        assertEquals("io.github.barkerd427.wgerwear", a.packageName)
        assertEquals(true, (a.keyToExtraMapping.getValue(EXTRA_START_TODAY) as ActionBuilders.AndroidBooleanExtra).value)
    }

    @Test
    fun openOnlyOpensTheApp() {
        val model = TileModel("Sign in", null, TileButton.OPEN)
        assertEquals(listOf("Sign in", "Open"), texts(model))
        val a = launches(model).single()
        assertEquals("io.github.barkerd427.wgerwear.MainActivity", a.className)
        assertTrue("never start_today", a.keyToExtraMapping.isEmpty())
    }

    @Test
    fun restDayHasNothingToTap() {
        val model = TileModel("Rest day", null, null)
        assertEquals(listOf("Rest day"), texts(model))
        assertTrue(launches(model).isEmpty())
        assertNull(model.button)
    }
}
