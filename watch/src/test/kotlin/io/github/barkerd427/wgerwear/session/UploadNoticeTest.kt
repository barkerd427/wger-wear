package io.github.barkerd427.wgerwear.session

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.barkerd427.wgerwear.Presence
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Task 7: when notification 43 is posted and cleared (the pure decision, and `watch()` around it). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UploadNoticeTest {
    private fun step(s: NoticeState, pending: Boolean = true, left: Boolean = true, active: Boolean = false) =
        noticeStep(s, pending, left, active)

    /** An armed state whose hold is over. */
    private fun over(s: NoticeState = NoticeState()): NoticeState = armed(s).let { holdEnded(it, it.serial) }

    @Test fun postsWhenTheHoldHasEndedWithRowsPendingAndTheAppLeft() {
        val a = armed(NoticeState())
        assertEquals(NoticeAction.NONE, step(a).second)
        assertEquals(NoticeAction.POST, step(holdEnded(a, a.serial)).second)
    }

    @Test fun armingResetsPostedAndHoldOverAndCountsUp() {
        val a = armed(NoticeState(armed = false, holdOver = true, posted = true, serial = 4))
        assertEquals(NoticeState(armed = true, holdOver = false, posted = false, serial = 5), a)
    }

    @Test fun aStaleSerialDoesNotEndANewerHold() {
        val first = armed(NoticeState())
        val second = armed(first)
        assertEquals(second, holdEnded(second, first.serial))
        assertEquals(true, holdEnded(second, second.serial).holdOver)
    }

    @Test fun anUnarmedStateIgnoresAHoldEnd() {
        val a = armed(NoticeState())
        assertEquals(disarmed(a), holdEnded(disarmed(a), a.serial))
    }

    @Test fun neverPostsWhileTheAppIsShown() {
        assertEquals(NoticeAction.NONE, step(over(), left = false).second)
        assertEquals(NoticeAction.POST, step(over(), left = true).second)
    }

    @Test fun postsOncePerFinish() {
        val (after, action) = step(over())
        assertEquals(NoticeAction.POST, action)
        assertEquals(NoticeAction.NONE, step(after).second)
    }

    @Test fun aSecondFinishPostsAgain() {
        val (posted, first) = step(over())
        assertEquals(NoticeAction.POST, first)
        assertEquals(NoticeAction.POST, step(over(posted)).second)
    }

    @Test fun aColdStartWithRowsPendingThenFinishPosts() {
        val cold = NoticeState(posted = true)
        assertEquals(NoticeAction.NONE, step(cold).second)
        assertEquals(NoticeAction.POST, step(over(cold)).second)
    }

    @Test fun noPostWhileASessionIsActive() {
        val off = disarmed(over())
        assertEquals(NoticeAction.NONE, step(off, active = true).second)
        assertEquals(NoticeAction.NONE, step(off, active = false).second)
    }

    @Test fun anArmedStateWaitsForTheSessionToEnd() {
        assertEquals(NoticeAction.NONE, step(over(), active = true).second)
    }

    @Test fun clearsOnceNothingIsPendingAndKeepsTheSerial() {
        assertEquals(NoticeState(serial = 3) to NoticeAction.CANCEL, step(NoticeState(posted = true, serial = 3), pending = false))
        assertEquals(NoticeState() to NoticeAction.NONE, step(NoticeState(), pending = false))
    }

    @Test fun rowsQueuedDuringTheHoldStillPostWhenTheArmWasMadeWithNothingPending() {
        val a = armed(NoticeState(posted = true))
        // Finish with nothing pending: the step must keep the arm (and its serial).
        val (afterEmpty, none) = step(a, pending = false)
        assertEquals(NoticeAction.NONE, none)
        assertEquals(a, afterEmpty)
        // The end steps queue rows during the hold; the hold ends; the person has left.
        assertEquals(NoticeAction.NONE, step(afterEmpty, left = false).second)
        val ended = holdEnded(afterEmpty, a.serial)
        assertEquals(NoticeAction.POST, step(ended, pending = true, left = true).second)
    }

    @Test fun rowsThatDrainWhileArmedDoNotPost() {
        val a = armed(NoticeState())
        val (queued, first) = step(a, pending = true, left = true) // the hold is still running
        assertEquals(NoticeAction.NONE, first)
        val (drained, second) = step(queued, pending = false, left = true)
        assertEquals(NoticeAction.NONE, second)
        assertEquals(NoticeAction.NONE, step(holdEnded(drained, a.serial), pending = false).second)
    }

    @Test fun neverPostsUnarmed() {
        assertEquals(NoticeAction.NONE, step(NoticeState()).second)
    }

    // ---- watch() --------------------------------------------------------------------------------

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    private fun posted() = shadowOf(manager).getNotification(UploadNotice.ID)

    private class Rig(
        val backlog: MutableStateFlow<UploadBacklog> = MutableStateFlow(UploadBacklog(1, 1, 0, 0, null)),
        val presence: MutableStateFlow<Presence> = MutableStateFlow(Presence.LEFT),
        val active: MutableStateFlow<Boolean> = MutableStateFlow(false),
    )

    private fun TestScope.watching(rig: Rig = Rig(), backlog: Flow<UploadBacklog> = rig.backlog): UploadNotice {
        shadowOf(context as Application).grantPermissions("android.permission.POST_NOTIFICATIONS")
        val notice = UploadNotice(context, NoticeInputs(backlog, rig.presence, rig.active), retryDelayMs = 1_000)
        backgroundScope.launch { notice.watch() }
        runCurrent()
        return notice
    }

    @Test fun rowsQueuedAfterAnEmptyFinishPostOnceTheHoldEnds() = runTest {
        val rig = Rig(backlog = MutableStateFlow(UploadBacklog.EMPTY))
        val notice = watching(rig)
        val serial = notice.arm() // everything uploaded at Finish
        runCurrent()
        rig.backlog.value = UploadBacklog(1, 1, 0, 0, null) // the end steps queue rows during the hold
        runCurrent()
        assertNull(posted())
        notice.holdEnded(serial) // the hold could not drain them; the app is left
        runCurrent()
        assertNotNull(posted())
    }

    @Test fun theNoticeIsNotPostedBeforeTheHoldEndsWhateverTheTiming() = runTest {
        val notice = watching()
        val serial = notice.arm() // Finish while the app is left; the hold's start (a slow read, a slow hop) is not seen
        advanceTimeBy(60_000)
        runCurrent()
        assertNull("no notice before the hold ended", posted())
        notice.holdEnded(serial)
        runCurrent()
        assertNotNull(posted())
    }

    @Test fun aStaleHoldEndDoesNotPostForANewerFinish() = runTest {
        val notice = watching()
        val older = notice.arm()
        val newer = notice.arm()
        notice.holdEnded(older)
        runCurrent()
        assertNull(posted())
        notice.holdEnded(newer)
        runCurrent()
        assertNotNull(posted())
    }

    @Test fun watchSurvivesAnInputThatThrows() = runTest {
        val rig = Rig()
        var attempts = 0
        val flaky = flow {
            if (attempts++ == 0) throw IllegalStateException("database busy")
            emitAll(rig.backlog)
        }
        val notice = watching(rig, flaky)
        advanceTimeBy(1_500) // the retry backoff
        runCurrent()
        val serial = notice.arm()
        notice.holdEnded(serial)
        runCurrent()
        assertEquals(2, attempts)
        assertNotNull(posted())
    }
}
