package io.github.barkerd427.wgerwear.core.session

import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.SetTarget
import io.github.barkerd427.wgerwear.core.model.SlotEntryPlan
import io.github.barkerd427.wgerwear.core.sync.LogRow
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutTest {
    private fun entry(id: Long, sets: Int = 3, reps: Double? = 10.0, weight: Double? = 135.0, unit: Int? = 2, rir: Double? = 2.0) =
        SlotEntryPlan(id, id + 1000, 0, "normal", sets, SetTarget(reps, 1, weight, null, unit, rir, 120), "")
    private fun day(vararg e: SlotEntryPlan) = DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push A", false, "", e.toList())
    private var n = 0L
    private fun log(
        slot: Long?, exercise: Long = (slot ?: 0) + 1000, reps: Double? = 10.0, weight: Double? = 135.0, rir: Double? = 2.0,
        unit: Int? = 2, repsUnit: Int? = 1,
    ) = LogRow("l${n++}", slot, exercise, reps, weight, rir, Instant.EPOCH.plusSeconds(n), unit, repsUnit)
    private fun logs(vararg slots: Long) = slots.map { log(it) }
    private val a = entry(1); private val b = entry(2, sets = 2); private val c = entry(3)
    private val d = day(a, b, c)
    private val timer = RestTimer(120_000, 120, false)
    private fun Workout.at() = Triple(current, onAllDone, rest != null)

    // carry-over
    @Test fun theNextSetStartsAtTheValuesJustLogged() {
        val w = startWorkout(d, emptyList()).withLogs(d, listOf(log(1, reps = 8.0, weight = 145.0, rir = 1.0)))
        assertEquals(ExercisePage(a, 1, 3, 8.0, 145.0, 1.0), w.pages[0])
    }
    @Test fun aNullValueInTheLogFallsBackToTheTargetForThatField() {
        val w = startWorkout(d, emptyList()).withLogs(d, listOf(log(1, reps = null, weight = 145.0, rir = null)))
        assertEquals(ExercisePage(a, 1, 3, 10.0, 145.0, 2.0), w.pages[0])
    }
    @Test fun theNewestMatchedLogOfThePageWins() {
        val logs = listOf(log(1, weight = 140.0), log(2, weight = 90.0), log(1, weight = 150.0))
        assertEquals(150.0, startWorkout(d, emptyList()).withLogs(d, logs).pages[0].weight)
    }
    @Test fun aLogMatchedToNoPageCarriesNothing() =
        assertEquals(140.0, startWorkout(d, emptyList()).withLogs(d, listOf(log(1, weight = 140.0), log(999, weight = 200.0))).pages[0].weight)
    @Test fun aRestartCarriesTheSameValues() {
        val logs = listOf(log(1, reps = 8.0, weight = 145.0))
        assertEquals(startWorkout(d, emptyList()).withLogs(d, logs).pages, startWorkout(d, logs).pages)
    }
    @Test fun anAdjustmentAfterTheCarryStays() {
        val one = listOf(log(1, weight = 145.0))
        val w = startWorkout(d, emptyList()).withLogs(d, one).adjusted(Field.WEIGHT, 1)
        assertEquals(150.0, w.pages[0].weight); assertEquals(setOf(1L), w.adjustedPages)
        assertEquals("same count: no carry", 150.0, w.withLogs(d, one + log(2)).pages[0].weight)
    }
    @Test fun aCountChangeReplacesAnAdjustmentAndClearsTheMark() {
        val w = startWorkout(d, emptyList()).adjusted(Field.WEIGHT, 1).withLogs(d, listOf(log(1, weight = 155.0)))
        assertEquals(155.0, w.pages[0].weight); assertEquals(emptySet<Long>(), w.adjustedPages)
    }
    @Test fun aDeletedLogCarriesFromTheNewestLeft() {
        val two = listOf(log(1, weight = 140.0), log(1, weight = 150.0))
        val w = startWorkout(d, two).withLogs(d, two.take(1))
        assertEquals(140.0, w.pages[0].weight)
        assertEquals(135.0, w.withLogs(d, emptyList()).pages[0].weight)
    }
    @Test fun aLogInAnotherRepsUnitCarriesWeightButNotReps() {
        val w = startWorkout(d, emptyList()).withLogs(d, listOf(log(1, reps = 7.0, weight = 150.0, rir = 3.0, repsUnit = 4)))
        assertEquals(ExercisePage(a, 1, 3, 10.0, 150.0, 3.0), w.pages[0])
    }
    @Test fun aLogInAnotherUnitCarriesRepsButNotItsWeight() {
        val w = startWorkout(d, emptyList()).withLogs(d, listOf(log(1, reps = 7.0, weight = 60.0, rir = 3.0, unit = 1)))
        assertEquals(ExercisePage(a, 1, 3, 7.0, 135.0, 3.0), w.pages[0])
    }
    @Test fun aWeightWithoutAUnitIsNotCarried() {
        val w = startWorkout(d, emptyList()).withLogs(d, listOf(log(1, reps = 7.0, weight = 150.0, unit = null)))
        assertEquals(ExercisePage(a, 1, 3, 7.0, 135.0, 2.0), w.pages[0])
    }
    @Test fun theNewestLogWinsOverWhatTheOwnerLastLogged() {
        val mine = log(1, weight = 150.0)
        val w = startWorkout(d, emptyList()).adjusted(Field.WEIGHT, 3).withLogs(d, listOf(mine))
        assertEquals(150.0, w.pages[0].weight)
        assertEquals("not the page's 150, not the plan's 135", 140.0, w.withLogs(d, listOf(mine, log(1, weight = 140.0))).pages[0].weight)
    }
    @Test fun aCarriedRirStaysWithinZeroToFive() =
        assertEquals(5.0, startWorkout(d, emptyList()).withLogs(d, listOf(log(1, rir = 9.0))).pages[0].rir)
    @Test fun eachPageKeepsItsLogsOldestFirst() {
        val logs = listOf(log(1), log(2), log(1))
        val w = startWorkout(d, logs)
        assertEquals(listOf(logs[0], logs[2]), w.doneSets(0)); assertEquals(listOf(logs[1]), w.doneSets(1)); assertEquals(emptyList<LogRow>(), w.doneSets(2))
    }
    @Test fun addSetOnADoneExerciseStartsAtTheLastLoggedValues() {
        val w = startWorkout(d, listOf(log(1), log(1), log(1, reps = 6.0, weight = 160.0))).select(0).addSet()
        assertEquals(ExercisePage(a, 3, 4, 6.0, 160.0, 2.0), w.pages[0])
    }

    // §5.1 at start
    @Test fun startWithNoLogsOpensTheFirstOpenEntry() {
        val w = startWorkout(d, emptyList())
        assertEquals(Triple(0, false, false), w.at())
        assertEquals(ExercisePage(a, 0, 3, 10.0, 135.0, 2.0), w.pages[0])
    }
    @Test fun startSkipsAZeroSetFirstEntry() = assertEquals(1, startWorkout(day(entry(1, sets = 0), b), emptyList()).current)
    @Test fun startIgnoresALogThatMatchesNoEntry() {
        val w = startWorkout(d, listOf(log(999)))
        assertEquals(0, w.current); assertEquals(listOf(0, 0, 0), w.pages.map { it.logged })
    }
    @Test fun startCountsALogWithoutSlotByItsExercise() = assertEquals(listOf(0, 1, 0), startWorkout(d, listOf(log(null, 1002))).pages.map { it.logged })
    @Test fun startRejoinsTheEntryOfTheMostRecentLogWhenItIsOpen() = assertEquals(1, startWorkout(d, logs(1, 2)).current)
    @Test fun startGoesForwardWhenTheLastLoggedEntryIsDone() {
        assertEquals(2, startWorkout(d, logs(1, 2, 2)).current)            // b done: c is after it
        assertEquals(0, startWorkout(d, logs(1, 3, 3, 3)).current)         // c done, nothing after: back to a
    }
    @Test fun startWithEveryEntryDoneShowsAllDoneOnTheLastLoggedEntry() =
        assertEquals(Triple(1, true, false), startWorkout(d, logs(1, 1, 1, 3, 3, 3, 2, 2)).at())
    @Test fun startOnAZeroSetDayShowsAllDoneOnTheLastEntry() =
        assertEquals(Triple(1, true, false), startWorkout(day(entry(1, sets = 0), entry(2, sets = 0)), emptyList()).at())
    @Test fun startWithNoEntriesShowsAllDone() {
        val w = startWorkout(day(), emptyList())
        assertEquals(Triple(0, true, false), w.at()); assertTrue(w.pages.isEmpty()); assertTrue(w.hasAllDonePage)
    }
    @Test fun startKeepsRirWithinZeroToFive() = assertEquals(5.0, startWorkout(day(entry(1, rir = 7.0)), emptyList()).pages[0].rir)

    // §5.3 the forward rule and the "Next" target
    @Test fun forwardTakesTheFirstOpenEntryAfter() = assertEquals(1, startWorkout(d, logs(1, 1, 1)).forwardFrom(0))
    @Test fun forwardGoesBackToTheFirstOpenEntryWhenNoneIsAfter() = assertEquals(0, startWorkout(d, logs(3, 3, 3)).forwardFrom(2))
    @Test fun forwardWithNothingOpenIsNull() = assertNull(startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).forwardFrom(1))
    @Test fun nextIsThePageItselfWhileItIsOpen() {
        val w = startWorkout(d, logs(1, 1, 1))
        assertEquals(1, w.nextFrom(1)); assertEquals(1, w.nextFrom(0))
    }

    // §5.2 swiping
    @Test fun selectMakesThePageCurrentAndKeepsEachPagesValues() {
        val w = startWorkout(d, emptyList()).adjusted(Field.WEIGHT, 1).select(1).adjusted(Field.REPS, -2).select(0)
        assertEquals(0, w.current); assertEquals(140.0, w.pages[0].weight); assertEquals(8.0, w.pages[1].reps)
    }
    @Test fun selectIgnoresTheAllDonePageWhileAnEntryIsOpenAndPagesOutOfRange() {
        val w = startWorkout(d, emptyList())
        assertEquals(w, w.select(3)); assertEquals(w, w.select(-1)); assertEquals(w, w.select(4))
    }
    @Test fun settlingOnAllDoneKeepsTheCurrentExercise() {
        val done = startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).select(0)
        assertEquals(Triple(0, false, false), done.at())
        assertEquals(Triple(0, true, false), done.select(3).at())
    }
    @Test fun thereIsNoAllDonePageDuringARest() {
        val w = startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).select(2).resting(timer)
        assertFalse(w.hasAllDonePage); assertEquals(w, w.select(3))
    }

    // §4.2 adjusters
    @Test fun adjustStepsFollowTheFieldAndUnit() {
        val lb = startWorkout(d, emptyList())
        assertEquals(140.0, lb.adjusted(Field.WEIGHT, 1).pages[0].weight)
        assertEquals(62.5, startWorkout(day(entry(1, weight = 60.0, unit = 1)), emptyList()).adjusted(Field.WEIGHT, 1).pages[0].weight)
        assertEquals(0.0, lb.adjusted(Field.REPS, -30).pages[0].reps)
        assertEquals(0.0, lb.adjusted(Field.WEIGHT, -40).pages[0].weight)   // never below 0
        val bare = startWorkout(day(entry(1, weight = null)), emptyList())
        assertEquals(bare, bare.adjusted(Field.WEIGHT, 0))                   // 0 steps changes nothing, not even a missing value
        assertEquals(5.0, lb.adjusted(Field.RIR, 9).pages[0].rir); assertEquals(0.0, lb.adjusted(Field.RIR, -9).pages[0].rir)
        assertEquals(5.0, startWorkout(day(entry(1, weight = null)), emptyList()).adjusted(Field.WEIGHT, 1).pages[0].weight) // from nothing: 0 + one step
    }
    @Test fun adjustWorksOnlyOnASetFace() {
        val resting = startWorkout(d, emptyList()).resting(timer)
        assertEquals(resting, resting.adjusted(Field.REPS, 1))
        val onDone = startWorkout(d, logs(1, 1, 1)).select(0)
        assertEquals(onDone, onDone.adjusted(Field.REPS, 1))
        val allDone = startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3))
        assertEquals(allDone, allDone.adjusted(Field.REPS, 1))
    }

    // §5.4 Add set
    @Test fun addSetOnAnOpenExerciseOnlyRaisesTheTotal() {
        val w = startWorkout(d, logs(1)).adjusted(Field.WEIGHT, 1).addSet()
        assertEquals(ExercisePage(a, 1, 4, 10.0, 140.0, 2.0), w.pages[0])
    }
    @Test fun addSetOnADoneExerciseReopensItAtTheTarget() {
        val w = startWorkout(d, logs(1, 1, 1)).select(0).addSet()
        assertEquals(ExercisePage(a, 3, 4, 10.0, 135.0, 2.0), w.pages[0]); assertEquals(4, w.pages[0].setIndex)
    }
    @Test fun addSetAfterMoreLogsThanPlanned() {
        val p = startWorkout(d, logs(1, 1, 1, 1, 1)).select(0).addSet().pages[0]
        assertEquals(6, p.sets); assertEquals(6, p.setIndex); assertTrue(p.open)
    }
    @Test fun addSetOnTheAllDonePageReopensTheCurrentExercise() {
        val w = startWorkout(d, logs(3, 3, 3, 2, 2, 1, 1, 1)).addSet()          // current = a (last logged)
        assertEquals(Triple(0, false, false), w.at()); assertEquals(4, w.pages[0].sets); assertFalse(w.hasAllDonePage)
    }
    @Test fun addSetIsNotOfferedDuringARest() {
        val w = startWorkout(d, logs(1)).resting(timer)
        assertEquals(w, w.addSet())
    }

    // §5.3 the logs change
    @Test fun aPhoneLogForTheCurrentExerciseMovesToTheNextSetAndResetsItsValues() {
        val w = startWorkout(d, emptyList()).adjusted(Field.WEIGHT, 1).withLogs(d, logs(1))
        assertEquals(ExercisePage(a, 1, 3, 10.0, 135.0, 2.0), w.pages[0]); assertEquals(0, w.current)
    }
    @Test fun aPhoneLogForAnotherExerciseOnlyUpdatesItsCount() {
        val w = startWorkout(d, emptyList()).adjusted(Field.WEIGHT, 1).withLogs(d, logs(2))
        assertEquals(0, w.current); assertEquals(140.0, w.pages[0].weight); assertEquals(1, w.pages[1].logged)
    }
    @Test fun logsAreCountedByEachPagesOwnEntryWhenTheDayNoLongerMatches() {
        val w = startWorkout(d, emptyList())
        assertEquals(listOf(0, 0, 1), w.withLogs(day(c, a), logs(3)).pages.map { it.logged })   // reordered
        assertEquals(listOf(1, 0, 0), w.withLogs(day(a), logs(1, 2)).pages.map { it.logged })   // shorter
    }
    @Test fun theCurrentExerciseFinishedFromThePhoneGoesForward() =                       // case 2
        assertEquals(Triple(1, false, false), startWorkout(d, emptyList()).withLogs(d, logs(1, 1, 1)).at())
    @Test fun theLastOpenExerciseFinishedFromThePhoneShowsAllDone() =                     // case 2 into All-done
        assertEquals(Triple(2, true, false), startWorkout(d, logs(1, 1, 1, 2, 2, 3)).withLogs(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).at())
    @Test fun theDayCompletedWhileOnAFinishedPageShowsAllDone() {                         // case 3
        val onA = startWorkout(d, logs(1, 1, 1, 2, 2)).select(0)
        assertEquals(Triple(0, true, false), onA.withLogs(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).at())
    }
    @Test fun aCompleteDayStaysOnTheFinishedPageTheWearerSwipedTo() {
        val all = logs(1, 1, 1, 2, 2, 3, 3, 3)
        val onA = startWorkout(d, all).select(0)
        assertEquals(Triple(0, false, false), onA.withLogs(d, all + log(3)).at())
    }
    @Test fun aDeletedLogReopensTheDayFromTheAllDonePage() {                              // case 4
        val w = startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).withLogs(d, logs(1, 1, 1, 2, 3, 3, 3))
        assertEquals(Triple(1, false, false), w.at())
    }
    @Test fun aDeletedLogReopensAFinishedPageInPlace() {
        val w = startWorkout(d, logs(1, 1, 1)).select(0).withLogs(d, logs(1, 1))
        assertEquals(Triple(0, false, false), w.at()); assertTrue(w.pages[0].open)
    }
    @Test fun aDeletedLogElsewhereLeavesTheWearerOnTheFinishedPage() {
        val w = startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).select(0).withLogs(d, logs(1, 1, 1, 2, 3, 3, 3))
        assertEquals(Triple(0, false, false), w.at()); assertFalse(w.hasAllDonePage)
    }
    @Test fun addedSetsSurviveALogChange() = assertEquals(4, startWorkout(d, emptyList()).addSet().withLogs(d, logs(2)).pages[0].sets)

    // §4.3, §5.3 case 1: the rest
    @Test fun logsDuringARestOnlyUpdateThePages() {
        val w = startWorkout(d, logs(1, 1)).resting(timer).withLogs(d, logs(1, 1, 1))
        assertEquals(Triple(0, false, true), w.at()); assertFalse(w.pages[0].open); assertEquals(1, w.nextFrom(0))
    }
    @Test fun theRestEndOnAnOpenPageShowsItsNextSet() = assertEquals(Triple(0, false, false), startWorkout(d, logs(1)).resting(timer).restEnded().at())
    @Test fun theRestEndOnADonePageGoesForward() = assertEquals(Triple(1, false, false), startWorkout(d, logs(1, 1)).resting(timer).withLogs(d, logs(1, 1, 1)).restEnded().at())
    @Test fun theRestEndFollowsThePageTheWearerSwipedTo() {
        val resting = startWorkout(d, logs(3, 3, 3, 1)).resting(timer)               // current = a (open); c is done
        assertEquals(Triple(1, false, false), resting.select(1).restEnded().at())    // an open page: its own set
        assertEquals(Triple(0, false, false), resting.select(2).restEnded().at())    // a done page: forward (none after c: back to a)
    }
    @Test fun theRestEndWithNothingOpenShowsAllDone() =
        assertEquals(Triple(2, true, false), startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3)).resting(timer).withLogs(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).restEnded().at())

    @Test fun aRestEndWithoutARestChangesNothing() {
        val onDone = startWorkout(d, logs(1, 1, 1)).select(0)
        assertEquals(onDone, onDone.restEnded())
    }

    @Test fun rulesDoNothingOnAnEmptyDay() {
        val w = startWorkout(day(), emptyList())
        for (r in listOf(w.select(0), w.adjusted(Field.REPS, 1), w.addSet(), w.withLogs(day(), listOf(log(1))))) assertEquals(w, r)
        assertNull(w.forwardFrom(0)); assertNull(w.nextFrom(0))
    }

    // §5.2 reopening the app
    @Test fun reopeningACompleteDayGoesToTheAllDonePage() =
        assertEquals(Triple(0, true, false), startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).select(0).reopened().at())
    @Test fun reopeningOtherwiseChangesNothing() {
        val open = startWorkout(d, logs(1)); val resting = startWorkout(d, logs(1, 1, 1, 2, 2, 3, 3, 3)).select(0).resting(timer)
        assertEquals(open, open.reopened()); assertEquals(resting, resting.reopened())
    }

    // §5.5
    @Test fun finishLabelSaysHowManyAreNotDone() {
        assertEquals("2 not done · tap again", finishConfirmLabel(2))
        assertEquals("1 not done · tap again", finishConfirmLabel(1))
        assertEquals("Tap again to finish", finishConfirmLabel(0))
    }
}
