package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Test

class UnpairedToolPresenceTest {
    @Test fun repeatedCallsDoNotInflateCountAndOtherGrantsDo() {
        val presence = UnpairedToolPresence({ 0L })
        presence.record("one", paired = false)
        presence.record("one", paired = false)
        assertEquals(1, presence.snapshot().count)
        presence.record("two", paired = false)
        assertEquals(2, presence.snapshot().count)
    }

    @Test fun pairedGrantDoesNotAppearAndRemovesPreviousUnpairedEntry() {
        val presence = UnpairedToolPresence({ 0L })
        presence.record("one", paired = true)
        assertEquals(0, presence.snapshot().count)
        presence.record("one", paired = false)
        presence.record("two", paired = false)
        presence.record("one", paired = true)
        assertEquals(1, presence.snapshot().count)
    }

    @Test fun lastActivityUsesMostRecentUnpairedGrantAndRoundsDown() {
        var now = 0L
        val presence = UnpairedToolPresence { now }
        presence.record("one", paired = false)
        now = 2000L
        presence.record("two", paired = false)
        now = 4999L
        assertEquals(UnpairedToolPresence.Snapshot(2, 2L), presence.snapshot())
        presence.record("two", paired = true)
        assertEquals(UnpairedToolPresence.Snapshot(1, 4L), presence.snapshot())
    }

    @Test fun doesNotExpireAfterAnHourOrADay() {
        var now = 0L
        val presence = UnpairedToolPresence { now }
        presence.record("one", paired = false)
        now = 86_400_500L
        assertEquals(UnpairedToolPresence.Snapshot(1, 86_400L), presence.snapshot())
    }

    @Test fun revokeClearsAllTrackedEntries() {
        val presence = UnpairedToolPresence({ 0L })
        presence.record("one", paired = false)
        presence.record("two", paired = false)
        presence.clear()
        assertEquals(0, presence.snapshot().count)
    }
}
