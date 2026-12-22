package io.github.barkerd427.wgerwear

import org.junit.Assert.assertEquals
import org.junit.Test

/** Task 7: when the person has left the app (not merely turned the screen off). */
class AppPresenceTest {
    @Test fun aScreenOffIsNotLeaving() {
        assertEquals(Presence.SCREEN_OFF, presenceStep(Presence.VISIBLE, PresenceEvent.STOPPED_NON_INTERACTIVE))
        assertEquals(Presence.VISIBLE, presenceStep(Presence.SCREEN_OFF, PresenceEvent.STARTED))
    }

    @Test fun navigatingAwayIsLeaving() {
        assertEquals(Presence.LEFT, presenceStep(Presence.VISIBLE, PresenceEvent.STOPPED_INTERACTIVE))
        assertEquals(Presence.LEFT, presenceStep(Presence.VISIBLE, PresenceEvent.FINISHED))
    }

    @Test fun wakingToTheWatchFaceIsLeaving() {
        assertEquals(Presence.LEFT, presenceStep(Presence.SCREEN_OFF, PresenceEvent.SCREEN_ON_NOT_STARTED))
        assertEquals(Presence.VISIBLE, presenceStep(Presence.VISIBLE, PresenceEvent.SCREEN_ON_NOT_STARTED))
    }
}
