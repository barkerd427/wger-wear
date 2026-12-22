package io.github.barkerd427.wgerwear.home

import io.github.barkerd427.wgerwear.core.auth.AuthState
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.TodayView
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.core.auth.StorageStatus
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeUiTest {
    private val day = DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push A", false, "", emptyList())
    private fun view(today: Today, done: Boolean = false, first: String? = "Bench press") = TodayView(today, done, first)

    @Test
    fun signInWinsOverEverything() {
        assertEquals(HomeState.SignIn(expired = false), homeUi(AuthState.SignedOut, view(Today.Workout(day, false)), 0, true).state)
        assertEquals(HomeState.SignIn(expired = true), homeUi(AuthState.NeedsSignIn, view(Today.Workout(day, false)), 0, true).state)
    }

    @Test
    fun todayStates() {
        assertEquals(HomeState.Loading, homeUi(AuthState.SignedIn, null, 0, true).state)
        assertEquals(HomeState.Workout("Push A", "Bench press", stale = true), homeUi(AuthState.SignedIn, view(Today.Workout(day, true)), 0, true).state)
        assertEquals(HomeState.Done, homeUi(AuthState.SignedIn, view(Today.Workout(day, false), done = true), 0, true).state)
        assertEquals(HomeState.Rest(stale = false), homeUi(AuthState.SignedIn, view(Today.Rest(false)), 0, true).state)
        assertEquals(HomeState.NoPlan, homeUi(AuthState.SignedIn, view(Today.NoPlan(false)), 0, true).state)
        // Never a rest day when rows were unreadable.
        assertEquals(HomeState.PartlyUnreadable, homeUi(AuthState.SignedIn, view(Today.NoPlan(true)), 0, true).state)
    }

    @Test
    fun footers() {
        val v = view(Today.Rest(false))
        assertNull(homeUi(AuthState.SignedIn, v, 0, true).footer)
        assertEquals(HomeUi.HR_REFUSED, homeUi(AuthState.SignedIn, v, 2, true).footer)
        assertEquals(HomeUi.HR_LOCAL, homeUi(AuthState.SignedIn, v, 0, false).footer)
        assertEquals(HomeUi.HR_LOCAL, homeUi(AuthState.SignedIn, v, 3, false).footer)
    }

    // ---- Task 7: what is waiting to upload ----------------------------------------------------

    @Test
    fun homeCarriesUploadLinesWhenSignedIn() {
        val ui = homeUi(AuthState.SignedIn, view(Today.Rest(false)), 0, true, UploadBacklog(3, 1, 0, 2, SyncProblem.UNREACHABLE))
        assertEquals(listOf("3 sets waiting to upload", "Can't reach the server", "2 items not accepted by the server"), ui.uploads)
        assertEquals(emptyList<String>(), homeUi(AuthState.SignedIn, view(Today.Rest(false)), 0, true).uploads)
    }

    @Test
    fun signedOutHasNoUploadLines() {
        val ui = homeUi(AuthState.SignedOut, null, 0, true, UploadBacklog(2, 1, 0, 1, SyncProblem.UNREACHABLE))
        assertEquals(HomeState.SignIn(expired = false), ui.state)
        assertEquals(emptyList<String>(), ui.uploads)
    }

    @Test
    fun needsSignInShowsTheCountButNotTheProblem() {
        val ui = homeUi(AuthState.NeedsSignIn, null, 0, true, UploadBacklog(2, 1, 0, 1, SyncProblem.UNREACHABLE))
        assertEquals(HomeState.SignIn(expired = true), ui.state)
        assertEquals(listOf("2 sets waiting to upload", "1 item not accepted by the server"), ui.uploads)
    }

    @Test
    fun homeNeverShowsTheOpenHint() {
        val ui = homeUi(AuthState.SignedIn, view(Today.Rest(false)), 0, true, UploadBacklog(2, 1, 0, 0, null))
        assertEquals(listOf("2 sets waiting to upload"), ui.uploads)
    }

    @Test
    fun homeShowsTheParkedCount() {
        val ui = homeUi(AuthState.SignedIn, view(Today.Rest(false)), 0, true, UploadBacklog(0, 0, 0, 7, null))
        assertEquals(listOf("7 items not accepted by the server"), ui.uploads)
    }

    @Test
    fun homeShowsExpiredHeartRate() {
        val v = view(Today.Rest(false))
        val expired = UploadBacklog(0, 0, 0, 0, null, hrExpired = 3)
        assertEquals("HR too old to upload", homeUi(AuthState.SignedIn, v, 0, true, expired).footer)
        assertEquals(HomeUi.HR_REFUSED, homeUi(AuthState.SignedIn, v, 1, true, expired).footer)
        assertEquals(HomeUi.HR_LOCAL, homeUi(AuthState.SignedIn, v, 0, false, expired).footer)
        assertNull(homeUi(AuthState.SignedIn, v, 0, true, expired.copy(hrExpired = 0)).footer)
    }

    @Test
    fun storageBusyOffersAResetOnlyAfterFiveFailuresAndFiveMinutes() {
        val t0 = 1_000_000L // elapsedRealtime ms
        val busy = StorageStatus(busy = true, failures = 1, sinceElapsedMs = t0)
        assertEquals(HomeState.StorageBusy(resetOffered = false), storageBusyState(busy, t0 + 60_000))
        // Review C1: both halves are needed. Five quick failures during a boot-time hiccup are not enough.
        assertEquals(HomeState.StorageBusy(resetOffered = false), storageBusyState(busy.copy(failures = 5), t0 + 60_000))
        // Nor is a long wait with few failed reads.
        assertEquals(HomeState.StorageBusy(resetOffered = false), storageBusyState(busy.copy(failures = 2), t0 + 600_000))
        assertEquals(HomeState.StorageBusy(resetOffered = false), storageBusyState(busy.copy(failures = 5), t0 + 299_999))
        assertEquals(HomeState.StorageBusy(resetOffered = true), storageBusyState(busy.copy(failures = 5), t0 + 300_000))
    }

    @Test
    fun resetOfferUsesTheElapsedClockSoAWallClockJumpCannotTriggerIt() {
        // Task 8 carry-over: only elapsedRealtime counts. 10 s of elapsed time is never 5 minutes,
        // whatever the wall clock did meanwhile (there is no wall-clock input at all).
        val busy = StorageStatus(busy = true, failures = 9, sinceElapsedMs = 50_000)
        assertFalse(storageBusyState(busy, 60_000).resetOffered)
        // A "now" before the first failure (cannot happen with a monotonic clock) never offers it.
        assertFalse(storageBusyState(busy, 0).resetOffered)
    }

    @Test
    fun busyStatusIsReEmittedEveryThirtySecondsSoTheTimeRuleIsExact() = runTest {
        val storage = MutableStateFlow(StorageStatus(busy = true, failures = 5, sinceElapsedMs = 0))
        val seen = mutableListOf<HomeState.StorageBusy>()
        // No new failure arrives after the first: only the ticker can flip the offer at 5 min.
        backgroundScope.launch {
            storage.tickWhileBusy().collect { seen += storageBusyState(it, currentTime) }
        }
        runCurrent()
        assertEquals(listOf(HomeState.StorageBusy(resetOffered = false)), seen)
        advanceTimeBy(HomeUi.BUSY_TICK.toMillis() * 9 + 1) // 4.5 min
        assertEquals(10, seen.size)
        assertFalse(seen.last().resetOffered)
        advanceTimeBy(HomeUi.BUSY_TICK.toMillis()) // 5 min
        assertTrue(seen.last().resetOffered)
        // Not busy any more: one emission, then no ticking.
        storage.value = StorageStatus()
        runCurrent()
        val n = seen.size
        advanceTimeBy(HomeUi.BUSY_TICK.toMillis() * 10)
        assertEquals(n, seen.size)
    }
}
