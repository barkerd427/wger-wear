package io.github.barkerd427.wgerwear.tile

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.MainActivity
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.seedStrengthToday
import io.github.barkerd427.wgerwear.session.until
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fix M3: the tile's START wiring in the real app. `MainActivity` launched with `start_today=true`
 * (what the tile's LaunchAction sends) while signed in on a strength day runs the home Start: the set
 * screen shows at once, even though the routine's description still carries an old `[coach-watch ...]`
 * line (check=1 kid=1), which the watch ignores. A relaunch from recents (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) opens nothing.
 */
@RunWith(AndroidJUnit4::class)
class TileStartTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val g get() = (context as App).graph

    @Before
    fun setUp() = runBlocking {
        grantSessionPermissions(context)
        g.tokenManager.load()
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "tile-start")) {}
        clearAccountData(g.db)
        seedStrengthToday(g)
    }

    @After
    fun tearDown() = runBlocking {
        g.sessions.close()
        runCatching { g.tokenManager.signOut() }
        clearAccountData(g.db)
    }

    private fun intent(flags: Int = 0) = Intent(context, MainActivity::class.java)
        .putExtra(EXTRA_START_TODAY, true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or flags)

    private fun shown(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    private suspend fun sessions() = g.db.get("SELECT count(*) FROM manager_workoutsession") { it.getLong(0)!! }

    @Test
    fun startTodayOpensTheSetScreen() = runBlocking<Unit> {
        ActivityScenario.launch<MainActivity>(intent()).use {
            until("set screen") { g.sessions.active.value?.vm?.state?.value is SessionState.Set }
            assertEquals("the session started at once", 1L, sessions())
            // End it, as the app's Finish does: a live session would outlive tearDown and the next test.
            val vm = g.sessions.active.value!!.vm
            vm.finish()
            until("finished") { vm.state.value is SessionState.Finished }
        }
    }

    @Test
    fun aRelaunchFromRecentsOpensNothing() = runBlocking<Unit> {
        ActivityScenario.launch<MainActivity>(intent(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).use {
            shown("Push A")
            Thread.sleep(2_000)
            assertNull("no session opened", g.sessions.active.value)
            assertEquals(0L, sessions())
        }
    }
}
