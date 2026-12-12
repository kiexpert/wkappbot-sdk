package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Test

class KakaoDisplayProbeTest {
    @Test fun toleratesStalePrimaryWindowUntilRequestedDisplayAppears() {
        var calls = 0
        assertEquals(setOf(0, 4), awaitKakaoDisplay(4, 4, {}) {
            if (++calls == 1) setOf(0) else setOf(0, 4)
        })
        assertEquals(2, calls)
    }

    @Test fun neverConfirmsOtherDisplays() {
        var calls = 0
        assertEquals(setOf(0, 3), awaitKakaoDisplay(4, 3, {}) { calls++; setOf(0, 3) })
        assertEquals(3, calls)
    }

    @Test fun stopsAtFirstExactMatch() {
        var calls = 0
        assertEquals(setOf(4), awaitKakaoDisplay(4, 3, {}) { calls++; setOf(4) })
        assertEquals(1, calls)
    }
}
