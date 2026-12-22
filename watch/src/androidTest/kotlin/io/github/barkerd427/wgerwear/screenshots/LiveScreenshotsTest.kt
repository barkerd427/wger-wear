package io.github.barkerd427.wgerwear.screenshots

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.barkerd427.wgerwear.App
import io.github.barkerd427.wgerwear.MainActivity
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.Presence
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.session.IdleNotification
import io.github.barkerd427.wgerwear.session.NoticeInputs
import io.github.barkerd427.wgerwear.session.UploadNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import io.github.barkerd427.wgerwear.session.grantSessionPermissions
import io.github.barkerd427.wgerwear.session.seedStrengthToday
import io.github.barkerd427.wgerwear.session.shell
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * docs/screenshots from the running app and the system UI: home, the "wger today" tile (added to the
 * tile carousel through the Wear debug surface) and the idle-prompt notification. Signed in with a fake
 * token and the TestPlans strength day (Push A / Bench press) seeded in the database, as TileStartTest
 * does; no server is contacted for what is shown. Regenerate with scripts/screenshots.sh.
 */
@RunWith(AndroidJUnit4::class)
class LiveScreenshotsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val g get() = (context as App).graph
    private val ui get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val tile = "${context.packageName}/io.github.barkerd427.wgerwear.tile.TodayTileService"
    private var tileIndex: Int? = null

    private companion object {
        const val DISPLAY = 454
    }

    @Before
    fun setUp() = runBlocking {
        grantSessionPermissions(context)
        g.tokenManager.load()
        g.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "screenshots")) {}
        clearAccountData(g.db)
        seedStrengthToday(g)
    }

    @After
    fun tearDown() = runBlocking {
        IdleNotification.cancel(context)
        tileIndex?.let { shell("am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation remove-tile --ecn component $tile") }
        shell("input keyevent KEYCODE_HOME")
        g.sessions.close()
        runCatching { g.tokenManager.signOut() }
        clearAccountData(g.db)
    }

    private fun screen(name: String) {
        Thread.sleep(1_500)
        Shots.save(name, ui.takeScreenshot()!!)
    }

    @Test
    fun homeTileAndNotification() {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Push A").fetchSemanticsNodes().isNotEmpty() }
            screen("home-today-live")
        }
        shell("input keyevent KEYCODE_HOME")
        Thread.sleep(1_500)
        // The idle prompt as it is answered: the notification list (swipe up on the watch face), then
        // the newest notification (ours) opened, then scrolled to its two actions.
        IdleNotification.show(context)
        Thread.sleep(1_500)
        shell("input swipe 227 440 227 40 300")
        Thread.sleep(1_000)
        shell("input tap 227 227")
        screen("notification-still-training")
        shell("input swipe 227 380 227 120 300")
        screen("notification-still-training-actions")
        shell("input keyevent KEYCODE_HOME")
        IdleNotification.cancel(context)

        val added = shell("am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile --ecn component $tile")
        tileIndex = Regex("""Index=\[(\d+)]""").find(added)?.groupValues?.get(1)?.toInt()
        assertTrue("tile added: $added", tileIndex != null)
        shell("am broadcast -a com.google.android.wearable.app.DEBUG_SYSUI --es operation show-tile --ei index $tileIndex")
        Thread.sleep(2_000)
        if (!tileOnScreen()) {
            shell("input keyevent KEYCODE_HOME")
            Thread.sleep(2_000)
            shell("am broadcast -a com.google.android.wearable.app.DEBUG_SYSUI --es operation show-tile --ei index $tileIndex")
            Thread.sleep(2_000)
        }
        if (!tileOnScreen()) fail("tile not on screen")
        screen("tile-today")
    }

    /** Polls up to 10 s for the seeded day's title and "Start" (TileModel) both visible inside the 454 x 454 display. */
    private fun tileOnScreen(): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        do {
            if (visibleOnDisplay("Push A") && visibleOnDisplay("Start")) return true
            Thread.sleep(500)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private fun visibleOnDisplay(text: String): Boolean {
        val root = ui.rootInActiveWindow ?: return false
        return root.findAccessibilityNodeInfosByText(text).any { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            node.isVisibleToUser && r.left >= 0 && r.left < r.right && r.right <= DISPLAY &&
                r.top >= 0 && r.top < r.bottom && r.bottom <= DISPLAY
        }
    }

    /** Notification 43 as the app posts it: one set pending, the app left, the hold over; opened from the notification list. */
    @Test
    fun uploadNotice() {
        val scope = CoroutineScope(Dispatchers.Default)
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        try {
            val inputs = NoticeInputs(flowOf(UploadBacklog(1, 1, 0, 0, null)), flowOf(Presence.LEFT), flowOf(false))
            val notice = UploadNotice(context, inputs)
            notice.holdEnded(notice.arm())
            scope.launch { notice.watch() }
            shell("input keyevent KEYCODE_HOME")
            Thread.sleep(2_500)
            assertTrue("notice 43 posted", nm.activeNotifications.any { it.id == UploadNotice.ID })
            shell("input swipe 227 440 227 40 300")
            Thread.sleep(1_000)
            screen("notification-upload")
        } finally {
            scope.cancel()
            nm.cancel(UploadNotice.ID)
            shell("input keyevent KEYCODE_HOME")
        }
    }
}
