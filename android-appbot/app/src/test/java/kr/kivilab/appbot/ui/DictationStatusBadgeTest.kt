package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Invented numbers only; no capture, model or archive is opened. */
class DictationStatusBadgeTest {
    @Test fun badgeShowsPresentationRowsNotAcousticTrackers() {
        val model = DictationStatusBadge.from(tracks = 1, queuedSamples = 320, droppedFrames = 0, droppedSamples = 0,
            silentStreams = 1, wallUs = 13_620_000, audioMs = 10_000)
        assertEquals("화면 행 1 · 큐 20ms · 어절검토 RTF 1.36", DictationStatusBadge.line(model))
        assertEquals("음향 트래커(WK-Hush): 미연결 · 무음 스트림 1\n드롭 프레임 0 · 드롭 샘플 0",
            DictationStatusBadge.details(model))
    }

    @Test fun queueIsMillisecondsAndDropUnitsRemainSeparate() {
        val model = DictationStatusBadge.from(tracks = 2, queuedSamples = 4_500, droppedFrames = 3, droppedSamples = 5,
            silentStreams = 2, wallUs = 500_000, audioMs = 1_000,
            diagnostics = DictationStatusBadge.Diagnostics(450, 2, 123, 456))
        assertEquals(281L, model.queuedMs)
        assertEquals(3L, model.droppedFrames)
        assertEquals(5L, model.droppedSamples)
        assertEquals("화면 행 2 · 큐 281ms · 어절검토 RTF 0.50", DictationStatusBadge.line(model))
        assertEquals("음향 트래커(WK-Hush): 미연결 · 무음 스트림 2\n드롭 프레임 3 · 드롭 샘플 5\n최대 큐 450ms · 어절검토 2회\n최근/최대 어절검토 계산 123/456ms",
            DictationStatusBadge.details(model))
    }

    @Test fun waitingFinalShowsCorrectionAndOptionalThreadHookOnlyWhenMeasured() {
        val waiting = DictationStatusBadge.from(1, 0, 0, 0, 0, 14_000_000, 10_000, correctingMs = 1_240)
        assertEquals("화면 행 1 · 큐 0ms · 어절검토 RTF 1.40 · 교정 1.2s", DictationStatusBadge.line(waiting))
        val threaded = waiting.copy(threads = DictationStatusBadge.Threads(active = 3, peak = 5))
        assertEquals("음향 트래커(WK-Hush): 미연결 · 무음 스트림 0\n드롭 프레임 0 · 드롭 샘플 0\n스레드 3/5",
            DictationStatusBadge.details(threaded))
        assertNull(waiting.threads)
    }

    @Test fun missingQueueAndUnmeasuredTimingNeverBecomeZeroCountsOrRatios() {
        val model = DictationStatusBadge.from(0, null, null, null, 0, 900_000, 0,
            diagnostics = DictationStatusBadge.Diagnostics(null, 0, 0, 0))
        assertEquals("화면 행 0 · 큐 — · 어절검토 RTF —", DictationStatusBadge.line(model))
        assertEquals("음향 트래커(WK-Hush): 미연결 · 무음 스트림 0\n드롭 프레임 — · 드롭 샘플 —\n최대 큐 — · 어절검토 0회",
            DictationStatusBadge.details(model))
        assertNull(model.rtf)
    }

    @Test fun negativeInputsAreClampedAndNoModelDrawsNoLines() {
        val model = DictationStatusBadge.from(-2, -320, -1, -4, -3, -100, 1_000, correctingMs = -50)
        assertEquals(0, model.tracks)
        assertEquals(0L, model.queuedMs)
        assertEquals(0L, model.droppedFrames)
        assertEquals(0L, model.droppedSamples)
        assertEquals("화면 행 0 · 큐 0ms · 어절검토 RTF 0.00 · 교정 0.0s", DictationStatusBadge.line(model))
        assertEquals(Triple(null, null, emptyList<DictationMetricHistory.Point>()), DictationStatusBadge.presentation(null))
    }

    @Test fun correctingWaitCountsFromFirstSightOfThatRowAndResetsWhenNoneWaits() {
        var clock = 10_000L
        val wait = DictationStatusBadge.CorrectingWait { clock }
        assertEquals(0L, wait.observe(7))
        clock = 11_240
        assertEquals(1_240L, wait.observe(7))
        clock = 11_500
        assertEquals(0L, wait.observe(8)) // another sentence waiting starts its own count
        assertNull(wait.observe(null))
        clock = 13_000
        assertEquals(0L, wait.observe(8))
    }

    @Test fun aSecondWaitingSentenceKeepsItsOwnWaitWhenTheFirstOneLeaves() {
        var clock = 20_000L
        val wait = DictationStatusBadge.CorrectingWait { clock }
        assertEquals(0L, wait.observe(listOf(7L)))
        clock = 20_600
        assertEquals(600L, wait.observe(listOf(7L, 8L))) // the next sentence ended while the first still waits
        clock = 21_500
        assertEquals(1_500L, wait.observe(listOf(7L, 8L)))
        clock = 22_000
        assertEquals(1_400L, wait.observe(listOf(8L))) // the first row left; the second is timed from its own first sighting
        clock = 23_000
        assertEquals(2_400L, wait.observe(listOf(8L)))
        assertNull(wait.observe(emptyList()))
        clock = 24_000
        assertEquals(0L, wait.observe(listOf(8L))) // cleared, then a new wait starts again
    }

    @Test fun oneWaitFunctionDoesNotResetASentenceWhenTheLinesAreListedAgain() {
        var clock = 5_000L
        val wait = DictationStatusBadge.CorrectingWait { clock }
        assertEquals(0L, wait.observe(listOf(3L, 3L))) // two lanes of the same sentence are one wait
        clock = 5_250
        assertEquals(250L, wait.observe(listOf(3L, 3L)))
    }
}
