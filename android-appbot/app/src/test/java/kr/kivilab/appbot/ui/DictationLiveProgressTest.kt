package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationLiveProgressTest {
    private val silence = ShortArray(320)
    private val voice = ShortArray(320) { 1400 }
    private class Detector : BoundedOfflineUtterance.Detector {
        override fun speech(frame: ShortArray) = frame[0] != 0.toShort()
        override fun reset() {}
    }

    @Test fun progressIsVisibleInsideRealEndpointCallAndNoExtraDecodeOrText() {
        val seen = mutableListOf<DictationLiveProgress?>()
        var decoded = 0
        val recognizer = BoundedOfflineUtterance(Detector(), decode = { _, _ ->
            decoded++
            assertEquals(DictationLiveProgress.Stage.DECODING, seen.last()!!.stage)
            OfflineDictationPipeline.Observation.Endpoint("실제 결과", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, probe = null, onProgress = { seen += it })
        repeat(10) { assertSame(OfflineDictationPipeline.Observation.None, recognizer.acceptPcm16(silence, 320)) }
        assertTrue(seen.isEmpty())
        repeat(6) { assertSame(OfflineDictationPipeline.Observation.None, recognizer.acceptPcm16(voice, 320)) }
        assertEquals(listOf(DictationLiveProgress.collecting(1, "▃"), DictationLiveProgress.collecting(5, "▃")), seen)
        assertEquals(0, decoded)
        repeat(31) { recognizer.acceptPcm16(silence, 320) }
        assertTrue(recognizer.acceptPcm16(silence, 320) is OfflineDictationPipeline.Observation.Endpoint)
        assertEquals(1, decoded)
        assertNull(seen.last())
        assertEquals(1, seen.count { it?.stage == DictationLiveProgress.Stage.DECODING })
        repeat(40) { recognizer.acceptPcm16(silence, 320) }
        assertNull(seen.last())
    }

    @Test fun liveShorthandIsRealBoundedAcousticSignalAndNotASecondDecode() {
        var now: DictationLiveProgress? = null
        var decodes = 0
        val low = ShortArray(320) { 80 }
        val highCrossing = ShortArray(320) { if (it % 2 == 0) 1400 else -1400 }
        val r = BoundedOfflineUtterance(Detector(), decode = { _, _ ->
            decodes++
            assertEquals(DictationLiveProgress.Stage.DECODING, now!!.stage)
            assertTrue(now!!.shorthand.startsWith("▁⠇"))
            assertTrue(now!!.shorthand.length <= 180)
            OfflineDictationPipeline.Observation.Endpoint("only actual decode", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, probe = null, onProgress = { now = it })
        repeat(5) { r.acceptPcm16(low, 320) }
        assertEquals("▁", now!!.shorthand)
        repeat(5) { r.acceptPcm16(highCrossing, 320) }
        assertEquals("▁⠇", now!!.shorthand)
        assertEquals(0, decodes)
        repeat(889) { r.acceptPcm16(voice, 320) }
        assertEquals(179, now!!.shorthand.length)
        assertTrue(r.acceptPcm16(voice, 320) is OfflineDictationPipeline.Observation.Endpoint)
        assertEquals(1, decodes)
        assertNull(now)
        r.acceptPcm16(highCrossing, 320)
        assertEquals("⠇", now!!.shorthand)
        r.reset()
        assertNull(now)
        repeat(10) { r.acceptPcm16(silence, 320) }
        assertNull(now)
    }

    @Test fun discardAndResetClearProgressWithoutCallingDecode() {
        val seen = mutableListOf<DictationLiveProgress?>()
        val r = BoundedOfflineUtterance(Detector(), decode = { _, _ -> error("must not decode") },
            probe = null, onProgress = { seen += it })
        r.acceptPcm16(voice, 320)
        assertNotNull(seen.last())
        r.reset()
        assertNull(seen.last())
        r.acceptPcm16(voice, 320)
        repeat(31) { r.acceptPcm16(silence, 320) }
        assertSame(OfflineDictationPipeline.Observation.Discard, r.acceptPcm16(silence, 320))
        assertNull(seen.last())
        assertFalse(seen.any { it?.stage == DictationLiveProgress.Stage.DECODING })
    }

    @Test fun lexicalPathReportsSamePhaseAndOnlyOneProbe() {
        var phase: DictationLiveProgress? = null
        var probes = 0
        var admitted = 0
        val r = BoundedOfflineUtterance(Detector(), decode = { _, _ -> error("no second decode") },
            probe = { _, _ ->
                probes++
                assertEquals(DictationLiveProgress.Stage.DECODING, phase?.stage)
                OfflineWhisperSession.LexicalProbe("실제 결과", null)
            }, onProgress = { phase = it })
        repeat(6) { r.acceptPcm16(voice, 320) }
        repeat(32) {
            r.acceptPcm16(silence, 320) { _, _, _ ->
                admitted++
                assertEquals(DictationLiveProgress.Stage.DECODING, phase?.stage)
            }
        }
        assertEquals(1, probes)
        assertEquals(1, admitted)
        assertNull(phase)
    }

    @Test fun failedDecoderAndPresentationCallbackNeverLeaveProgress() {
        var last: DictationLiveProgress? = null
        val r = BoundedOfflineUtterance(Detector(), decode = { _, _ -> error("synthetic decoder failure") },
            probe = null, onProgress = {
                last = it
                if (it?.stage == DictationLiveProgress.Stage.COLLECTING) error("display failure")
            })
        repeat(6) { r.acceptPcm16(voice, 320) }
        repeat(31) { r.acceptPcm16(silence, 320) }
        try {
            r.acceptPcm16(silence, 320)
            fail("decode failed")
        } catch (_: IllegalStateException) {}
        assertNull(last)
        assertTrue(r.betweenUtterances)
    }

    @Test fun verifiedProducerSnapshotDisplaysIndependentRowsAndNoPhantomProgress() {
        val a = DictationLiveRows.Row("synthetic-a", LocalCaptionPreview.View("", "첫 발화"))
        val b = DictationLiveRows.Row("synthetic-b", LocalCaptionPreview.View("", "둘째 발화"))
        val progress = DictationLiveProgress.collecting(25)
        val initial = DictationLiveRows.Snapshot(listOf(a,b), progress)
        assertEquals(listOf(a,b), initial.displayRows())
        assertNull(initial.displayProgress())
        val updated = a.copy(view = LocalCaptionPreview.View("첫", " 발화 수정"))
        val next = DictationLiveRows.Snapshot(listOf(a,b,updated), progress)
        assertEquals(listOf(updated,b), next.displayRows())
        assertEquals(initial.displayRows().map { it.key }, next.displayRows().map { it.key })
        assertEquals(listOf(a,b), initial.displayRows())
        val noText = DictationLiveRows.Snapshot(emptyList(), progress)
        assertTrue(noText.displayRows().isEmpty())
        assertEquals(progress, noText.displayProgress())
    }
}
