package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KakaoWindowSelectionTest {
    private val primary = KakaoWindow(KakaoWindowKey(0, 45), "primary")
    private val split = KakaoWindow(KakaoWindowKey(0, 46), "split")
    private val offscreen = KakaoWindow(KakaoWindowKey(4, 91), "offscreen")

    @Test fun exactReadDoesNotQueryOrMoveFocusForSamePackageWindows() {
        val windows = listOf(primary, split, offscreen)
        assertEquals(offscreen, selectKakaoWindow(windows, offscreen.key) { error("must not query active") })
        assertEquals(split, selectKakaoWindow(windows, split.key) { error("must not query active") })
    }

    @Test fun wrongDisplayOrDelayedRootNeverFallsBackToPrimary() {
        assertNull(selectKakaoWindow(listOf(primary), offscreen.key) { error("must not query active") })
        assertNull(selectKakaoWindow(listOf(primary, offscreen), KakaoWindowKey(0, 91)) { null })
        assertEquals(offscreen, selectKakaoWindow(listOf(primary, offscreen), offscreen.key) { null })
    }

    @Test fun unpinnedReadKeepsDeliberateForegroundAndRefusesAmbiguity() {
        assertEquals(primary, selectKakaoWindow(listOf(primary, offscreen), null) { 45 })
        assertEquals(offscreen, selectKakaoWindow(listOf(offscreen), null) { null })
        assertNull(selectKakaoWindow(listOf(primary, offscreen), null) { null })
    }

    @Test fun delayedOrReplacedRootStopsPaginatedReadWithoutFollowingFocus() {
        assertNull(offscreen.resolveAgain { null })
        assertNull(offscreen.resolveAgain { KakaoWindow(offscreen.key, "replacement root") })
        assertNull(offscreen.resolveAgain { primary })
        val windows = listOf(primary, offscreen.copy())
        assertEquals(offscreen, offscreen.resolveAgain { key ->
            selectKakaoWindow(windows, key) { error("focus changed; do not query it") }
        })
    }

    @Test fun duplicateExactKeysAreNotAccepted() {
        assertNull(selectKakaoWindow(listOf(offscreen, offscreen.copy(root = "other")),
            offscreen.key) { null })
    }
}
