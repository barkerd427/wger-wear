package io.github.barkerd427.wgerwear.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-7 (T10 N2): the foreground service's pending starts are counted, so a stop never stops the service
 * from outside while any `startForegroundService()` is unanswered, and an answer only stops the service
 * when no session is current and no other start is pending (with `stopSelf(startId)` on top).
 */
class StartLedgerTest {
    private val a = Ongoing("Push A", 0, "Workout in progress")
    private val b = Ongoing("Talk test", 0, "Recording")

    @Test
    fun aStopWhileAStartIsPendingIsLeftToTheAnswer() {
        val l = StartLedger()
        val ta = l.requested(a)
        assertFalse("pending start: never stopped from outside", l.stopped(ta))
        val (shown, pending) = l.answering()
        assertEquals(null, shown)
        assertTrue(pending)
        assertTrue("answered, nothing current, nothing pending: stop", l.answered(ok = true))
    }

    /** The race from the Task 10 review: start A, stop, start B lands before A's answer completes. */
    @Test
    fun aSecondStartBeforeTheFirstAnswerKeepsTheService() {
        val l = StartLedger()
        val ta = l.requested(a)
        l.stopped(ta)
        assertEquals(null, l.answering().first) // #1 reads: nothing current
        l.requested(b) // start B lands
        assertFalse("B is current and pending: #1 must not stop the service", l.answered(ok = true))
        assertEquals(b, l.answering().first) // #2
        assertFalse(l.answered(ok = true))
    }

    /** Two starts answered in turn: a stop between them waits for the second answer. */
    @Test
    fun twoPendingStartsAreCounted() {
        val l = StartLedger()
        l.requested(a)
        val tb = l.requested(b)
        l.answering()
        assertFalse(l.answered(ok = true))
        assertFalse("one start still pending", l.stopped(tb))
        l.answering()
        assertTrue("the last answer completes the stop", l.answered(ok = true))
    }

    @Test
    fun aFailedStartIsNotPending() {
        val l = StartLedger()
        val ta = l.requested(a)
        l.failed()
        assertTrue(l.stopped(ta))
        assertEquals(null to false, l.answering())
    }

    @Test
    fun aRunningSessionIsKept() {
        val l = StartLedger()
        val ta = l.requested(a)
        l.answering()
        assertFalse(l.answered(ok = true))
        assertTrue(l.stopped(ta))
    }

    /** Task 6: a hold that ends after a newer session started must not stop that session's service. */
    @Test
    fun aStaleOwnerStopLeavesTheNewerOwner() {
        val l = StartLedger()
        val ta = l.requested(Ongoing("A", 0, "x"))
        l.answered(ok = true)
        val tb = l.requested(Ongoing("B", 0, "y"))
        l.answered(ok = true)
        assertFalse(l.stopped(ta))
        assertEquals("B", l.answering().first?.label)
        assertNull(l.update(ta, "Syncing…"))
        assertEquals("Syncing…", l.update(tb, "Syncing…")?.text)
        assertTrue(l.stopped(tb))
    }

    /** Task 6: only a service that really went foreground can show the hold's text (and so hold). */
    @Test
    fun updateIsANoOpUntilForeground() {
        val l = StartLedger()
        val ta = l.requested(Ongoing("A", 0, "x"))
        assertFalse(l.isForeground(ta))
        assertNull(l.update(ta, "Syncing…"))
        l.answered(ok = false)
        assertFalse(l.isForeground(ta))
        assertNull(l.update(ta, "Syncing…"))
        val tb = l.requested(Ongoing("B", 0, "y"))
        l.answered(ok = true)
        assertTrue(l.isForeground(tb))
        assertNotNull(l.update(tb, "Syncing…"))
    }
}
