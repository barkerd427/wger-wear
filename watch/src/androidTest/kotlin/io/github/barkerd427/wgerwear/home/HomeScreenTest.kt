package io.github.barkerd427.wgerwear.home

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.core.auth.AuthState
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.TokenManager
import io.github.barkerd427.wgerwear.core.auth.TokenStore
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.model.DayPlan
import io.github.barkerd427.wgerwear.core.model.Today
import io.github.barkerd427.wgerwear.core.sync.SignInRequiredException
import io.github.barkerd427.wgerwear.core.sync.TodayView
import io.github.barkerd427.wgerwear.core.sync.TokenGate
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.put
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A fake Graph: the home inputs are plain flows; auth can come from a real [TokenManager]. */
private class FakeGraph(
    auth: Flow<AuthState>,
    val today: MutableStateFlow<TodayView?> = MutableStateFlow(null),
    val hrRefused: MutableStateFlow<Int> = MutableStateFlow(0),
    sinkEnabled: Boolean = true,
) : HomeSource {
    override val home: Flow<HomeUi> = combine(auth, today, hrRefused) { a, t, r -> homeUi(a, t, r, sinkEnabled) }
    var signIns = 0
}

@RunWith(AndroidJUnit4::class)
class HomeScreenTest {
    @get:Rule val compose = createComposeRule()

    private val day = DayPlan(7, 21, 1, LocalDate.parse("2026-11-01"), "Push A", false, "", emptyList())
    private fun signedIn() = MutableStateFlow(AuthState.SignedIn)

    private fun show(graph: FakeGraph) = compose.setContent { HomeRoute(graph, onSignIn = { graph.signIns++ }) }

    @Test
    fun signedOutShowsSignIn() {
        val g = FakeGraph(MutableStateFlow(AuthState.SignedOut))
        show(g)
        compose.onNodeWithText("Sign in").assertExists().performClick()
        compose.runOnIdle { assertEquals(1, g.signIns) }
    }

    @Test
    fun workoutShowsLabelFirstExerciseAndStale() {
        val g = FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.Workout(day, stale = false), false, "Bench press")))
        show(g)
        compose.onNodeWithText("Push A").assertExists()
        compose.onNodeWithText("Bench press").assertExists()
        compose.onNodeWithText("may have changed").assertDoesNotExist()
        g.today.value = TodayView(Today.Workout(day, stale = true), false, "Bench press")
        compose.onNodeWithText("may have changed").assertExists()
    }

    @Test
    fun restDay() {
        show(FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.Rest(false), false, null))))
        compose.onNodeWithText("Rest day").assertExists()
    }

    @Test
    fun noPlan() {
        show(FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.NoPlan(false), false, null))))
        compose.onNodeWithText("No plan").assertExists()
    }

    @Test
    fun partlyUnreadableIsNeverRestDay() {
        show(FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.NoPlan(partlyUnreadable = true), false, null))))
        compose.onNodeWithText("Plan partly unreadable — check the phone app").assertExists()
        compose.onNodeWithText("Rest day").assertDoesNotExist()
    }

    @Test
    fun done() {
        show(FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.Workout(day, false), true, "Bench press"))))
        compose.onNodeWithText("Done ✓").assertExists()
        compose.onNodeWithText("Push A").assertDoesNotExist()
    }

    @Test
    fun hrRefusedFooter() {
        val g = FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.Rest(false), false, null)))
        show(g)
        compose.onNodeWithText("HR not accepted by server").assertDoesNotExist()
        g.hrRefused.value = 1
        compose.onNodeWithText("HR not accepted by server").assertExists()
    }

    @Test
    fun sinkDisabledFooter() {
        show(FakeGraph(signedIn(), MutableStateFlow(TodayView(Today.Rest(false), false, null)), sinkEnabled = false))
        compose.onNodeWithText("HR stays on the watch").assertExists()
    }

    @Test
    fun needsSignInAfterUploadsSecond401ShowsSignIn() {
        val json = headersOf("Content-Type", "application/json")
        val idp = MockEngine { respond("""{"access_token":"at-2","expires_in":3600,"refresh_token":"rt-2"}""", HttpStatusCode.OK, json) }
        val store = object : TokenStore {
            var t: Tokens? = Tokens("at-1", "rt-1", Instant.now().plusSeconds(3600), Oidc.SCOPES)
            override suspend fun load() = t
            override suspend fun save(t: Tokens) { this.t = t }
            override suspend fun clear() { t = null }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tm = TokenManager(Oidc(HttpClient(idp), "http://wger.test", "wger-wear"), store, Clock.systemUTC(), scope)
        runBlocking { tm.load() }
        val g = FakeGraph(tm.state, MutableStateFlow(TodayView(Today.Workout(day, false), false, "Bench press")))
        show(g)
        compose.onNodeWithText("Push A").assertExists()

        // An upload: 401, one refresh, 401 again -> needsSignIn (F17).
        val api = HttpClient(MockEngine { respond("", HttpStatusCode.Unauthorized) })
        val failed = runCatching {
            runBlocking { TokenGate(tm).send { token -> api.put("http://wger.test/api/v2/upload-powersync-data") { bearerAuth(token) } } }
        }.exceptionOrNull()
        assertTrue(failed is SignInRequiredException)
        assertEquals(AuthState.NeedsSignIn, tm.state.value)
        compose.onNodeWithText("Sign in").assertExists()
        compose.onNodeWithText("Push A").assertDoesNotExist()
    }

    private class FixedSource(ui: HomeUi) : HomeSource {
        override val home: Flow<HomeUi> = MutableStateFlow(ui)
    }

    @Test
    fun storageBusyShowsRetryingWithoutReset() {
        compose.setContent { HomeRoute(FixedSource(HomeUi(HomeState.StorageBusy(resetOffered = false), null))) }
        compose.onNodeWithText("Secure storage not ready — retrying").assertExists()
        compose.onNodeWithText(HomeUi.RESET).assertDoesNotExist()
        compose.onNodeWithText("Sign out").assertDoesNotExist()
    }

    @Test
    fun storageBusyResetNeedsTwoTaps() {
        var resets = 0
        compose.setContent { HomeRoute(FixedSource(HomeUi(HomeState.StorageBusy(resetOffered = true), null)), onReset = { resets++ }) }
        compose.onNodeWithText("Secure storage not ready — retrying").assertExists()
        compose.onNodeWithText("Reset sign-in (unsent data on this watch is deleted)").performClick()
        compose.runOnIdle { assertEquals(0, resets) }
        compose.onNodeWithText("Tap again to reset").performClick()
        compose.runOnIdle { assertEquals(1, resets) }
    }

    @Test
    fun noticeIsShown() {
        compose.setContent {
            HomeRoute(FixedSource(HomeUi(HomeState.NoPlan, null)), notice = "Sign-out failed (TokenStorageBusy); try again")
        }
        compose.onNodeWithText("Sign-out failed (TokenStorageBusy); try again").assertExists()
    }
}
