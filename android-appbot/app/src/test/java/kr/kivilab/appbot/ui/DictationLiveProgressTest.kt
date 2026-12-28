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

    @Test fun currentCaptureIsNeutralBeforeVadOrWhenDecodeBackloggedAndActuallyUnclassified() {
        val collecting = DictationLiveProgress.collecting(5, "▃")
        val decoding = DictationLiveProgress.decoding(3200, "▃")
        val candidate = DictationLiveProgress.unclassified("▁")
        assertSame(decoding, DictationLiveRows.selectProgress(decoding, false) { error("no optional read") })
        assertSame(collecting, DictationLiveRows.selectProgress(collecting, true) { error("no optional read") })
        // No VAD-approved utterance yet: accept only real unclassified capture evidence.
        for (backlogged in listOf(false, true)) {
            assertSame(candidate, DictationLiveRows.selectProgress(null, backlogged) { candidate })
            assertNull(DictationLiveRows.selectProgress(null, backlogged) { null })
            assertNull(DictationLiveRows.selectProgress(null, backlogged) { collecting })
            assertNull(DictationLiveRows.selectProgress(null, backlogged) { decoding })
        }
        assertSame(candidate, DictationLiveRows.selectProgress(decoding, true) { candidate })
        assertSame(decoding, DictationLiveRows.selectProgress(decoding, true) { null })
        assertSame(decoding, DictationLiveRows.selectProgress(decoding, true) { collecting })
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

    @Test fun leadRingDisplaysOnlyLastHundredMsAfterVadAndKeepsActualAsrLead() {
        var now: DictationLiveProgress? = null
        var decoded = 0
        val r = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0].toInt() == 1400
            override fun reset() {}
        }, decode = { pcm, count ->
            decoded++
            // Full existing 200ms pre-roll remains chronological and unmodified.
            assertEquals((2013..2017).toList() + (80..84).toList(), List(10) { pcm[it * 320].toInt() })
            assertEquals(20 * 320, count)
            assertTrue(now!!.shorthand.startsWith("▁▃"))
            OfflineDictationPipeline.Observation.Endpoint("real synthetic endpoint", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, probe = null, retainLeadingAudio = true, onProgress = { now = it })
        fun feed(value: Int) = r.acceptPcm16(ShortArray(320) { value.toShort() }, 320)
        for (i in 2001..2017) feed(i)
        for (i in 80..84) feed(i)
        assertEquals(DictationLiveProgress.Stage.UNCLASSIFIED, now!!.stage)
        assertEquals(0, decoded)
        feed(1400)
        assertEquals("▁▃", now!!.shorthand)
        repeat(4) { feed(1400) }
        repeat(32) { feed(0) }
        assertEquals(1, decoded)
        assertNull(now)
    }

    @Test fun partialLeadDisplaysSeparateRealSignalAndResetClearsIt() {
        var now: DictationLiveProgress? = null
        val r = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0].toInt() == 1400
            override fun reset() {}
        }, decode = { _, _ -> error("no endpoint here") }, probe = null,
            retainLeadingAudio = true, onProgress = { now = it })
        fun feed(value: Int) = r.acceptPcm16(ShortArray(320) { value.toShort() }, 320)
        feed(80); feed(90)
        assertNull(now)
        feed(1400)
        assertEquals("▁▃", now!!.shorthand)
        r.reset()
        assertNull(now)
        feed(1400)
        assertEquals("▃", now!!.shorthand)
        r.reset()
        repeat(1000) { feed(80) }
        assertEquals(DictationLiveProgress.unclassified("▁".repeat(12)), now)
        repeat(5) { feed(0) }
        assertNull(now)
    }

    @Test fun negativeActivityIsBoundedAndNeverAdmittedAsSpeech() {
        var now: DictationLiveProgress? = null
        var callbacks = 0
        val r = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = false
            override fun reset() {}
        }, decode = { _, _ -> error("no decoder for unclassified signal") }, probe = null,
            retainLeadingAudio = true, onProgress = { now = it; callbacks++ })
        val signal = ShortArray(320) { if (it % 2 == 0) 80 else -80 }
        repeat(4) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(signal, 320)) }
        assertNull(now)
        assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(signal, 320))
        assertEquals(DictationLiveProgress.unclassified("⠁"), now)
        val line = DictationChatPresentation.pending(now!!)
        assertEquals("언논 1 : =EQ", line.prefix + line.text)
        assertEquals(DictationChatPresentation.State.UNCLASSIFIED, line.state)
        repeat(5000) { assertSame(OfflineDictationPipeline.Observation.None, r.acceptPcm16(signal, 320)) }
        assertEquals(12, now!!.shorthand.length)
        assertTrue(callbacks <= 1001)
        assertTrue(r.betweenUtterances)
        repeat(5) { r.acceptPcm16(silence, 320) }
        assertNull(now)
        repeat(20) { r.acceptPcm16(ShortArray(320) { 10 }, 320) }
        assertNull(now)
        repeat(5) { r.acceptPcm16(signal, 320) }
        r.reset()
        assertNull(now)
        repeat(4) { r.acceptPcm16(signal, 320) }
        assertNull(now)
    }

    @Test fun splitPartialLeadRemainsBoundedByExistingEndpointLimit() {
        var now: DictationLiveProgress? = null
        var decoded = 0
        val r = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0].toInt() == 1400
            override fun reset() {}
        }, decode = { _, count ->
            decoded++
            // One partial lead glyph + ceil(899/5) speech glyphs, no new audio cap.
            assertEquals(181, now!!.shorthand.length)
            assertEquals(288_000, count)
            OfflineDictationPipeline.Observation.Discard
        }, probe = null, retainLeadingAudio = true, onProgress = { now = it })
        r.acceptPcm16(ShortArray(320) { 80 }, 320)
        repeat(899) { r.acceptPcm16(voice, 320) }
        assertEquals(1, decoded)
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

    @Test fun chatProjectionPreservesRealTextAndLabelsOnlyKnownAnonymousSource() {
        val confirmed = DictationChatPresentation.confirmed("실제 확정 문장과 수정 원문")
        assertEquals("익명 : 실제 확정 문장과 수정 원문", confirmed.prefix + confirmed.text)
        assertEquals(DictationChatPresentation.State.FINAL, confirmed.state)
        val a = DictationLiveRows.Row("opaque-actual-stream-a", LocalCaptionPreview.View("첫", " 발화"))
        val b = DictationLiveRows.Row("opaque-actual-stream-b", LocalCaptionPreview.View("", "둘째 발화"))
        val progress = DictationLiveProgress.collecting(5, "▃")
        val snapshot = DictationLiveRows.Snapshot(listOf(a,b), progress)
        assertNull(snapshot.displayProgress())
        val aliases = DictationLiveRows.UnknownAliases()
        val lines = aliases.project(snapshot).map(DictationChatPresentation::live)
        assertEquals(listOf("언논 1 : 첫 발화", "언논 2 : 둘째 발화"), lines.map { it.prefix + it.text })
        assertEquals(listOf("첫", ""), lines.map { it.stable })
        assertTrue(lines.all { it.state == DictationChatPresentation.State.PARTIAL && !it.acoustic })
        assertNotEquals(a.key, b.key)
        val changed = snapshot.copy(rows = listOf(a.copy(view = LocalCaptionPreview.View("첫", " 발화 갱신")), b))
        assertEquals(listOf("언논 1 : 첫 발화 갱신", "언논 2 : 둘째 발화"),
            aliases.project(changed).map { DictationChatPresentation.live(it).let { line -> line.prefix + line.text } })
    }

    @Test fun chatPendingCodesAreCanonicalBase64ActualBinsNotGlyphsOrPhonemes() {
        val glyphs = "·▁▂▃▄⠁⠃⠇⡇"
        val ascii = DictationChatPresentation.encodeAcoustic(glyphs)
        assertEquals("8QEjRWeP", ascii)
        assertEquals("AQ", DictationChatPresentation.encodeAcoustic("▁"))
        assertEquals("AxE", DictationChatPresentation.encodeAcoustic("▃⠁"))
        assertEquals("BBQA", DictationChatPresentation.encodeAcoustic("▄⡇·"))
        assertArrayEquals(byteArrayOf(0xf1.toByte(), 0x01, 0x23, 0x45, 0x67, 0x8f.toByte()), java.util.Base64.getUrlDecoder().decode(ascii))
        assertEquals(glyphs, DictationChatPresentation.decodeAcoustic("AAECAwQREhMU"))
        assertEquals(glyphs, DictationChatPresentation.decodeAcoustic(ascii!!))
        val line = DictationChatPresentation.pending(DictationLiveProgress.collecting(45, glyphs))
        assertEquals("언논 1 : =8QEjRWeP", line.prefix + line.text)
        assertTrue(line.acoustic)
        assertEquals(DictationChatPresentation.State.COLLECTING, line.state)
        assertTrue(line.text.all { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_" })
        assertEquals(DictationChatPresentation.State.DECODING,
            DictationChatPresentation.pending(DictationLiveProgress.decoding(28800, "▁")).state)
        for (bad in listOf("", "▁X", "unknown", "ㅏ")) {
            val pending = DictationChatPresentation.pending(DictationLiveProgress.collecting(5,bad))
            assertEquals("언논 1 : (속기 중)…", pending.prefix + pending.text)
            assertFalse(pending.acoustic)
        }
        assertNull(DictationChatPresentation.decodeAcoustic("A"))
        assertNull(DictationChatPresentation.decodeAcoustic("AQ==")) // noncanonical padding
        assertNull(DictationChatPresentation.decodeAcoustic("Ag=="))
        assertNull(DictationChatPresentation.decodeAcoustic("BQ")) // unknown feature byte
        assertNull(DictationChatPresentation.decodeAcoustic("AR")) // noncanonical tail bits
        assertEquals("▃⠁", DictationChatPresentation.decodeAcoustic("AxE"))
    }

    @Test fun neutralShadowIsSubtleAndRequiresIndependentReadableContrast() {
        val light = DictationNeutralShadow.appearance(1f, 0f, 1f)!!
        val dark = DictationNeutralShadow.appearance(0f, 1f, 1f)!!
        val large = DictationNeutralShadow.appearance(1f, 0f, 2f)!!
        assertTrue(light.alpha in 0f..0.30f)
        assertTrue(dark.alpha in 0f..0.30f)
        assertTrue(large.blurDp < light.blurDp)
        assertTrue(large.offsetDp <= 0.25f)
        assertNull(DictationNeutralShadow.appearance(.5f, .48f, 1f))
        assertNull(DictationNeutralShadow.appearance(Float.NaN, 0f, 1f))
        assertNull(DictationNeutralShadow.appearance(1f, 0f, 0f))
    }

    @Test fun idleAndProcessingKeepOneSlotOnlyDuringActiveCapture() {
        val idle = DictationLiveRows.Snapshot(emptyList(), null, captureActive = true)
        assertTrue(idle.showProgressSlot())
        assertNull(idle.displayProgress())
        assertEquals("(대기 중)…", DictationChatPresentation.pending(null).text)
        for (progress in listOf(DictationLiveProgress.unclassified("▁"),
            DictationLiveProgress.collecting(5), DictationLiveProgress.decoding(1600))) {
            val next = idle.copy(progress = progress)
            assertTrue(next.showProgressSlot())
            assertEquals(progress, next.displayProgress())
            assertTrue(next.displayRows().isEmpty())
        }
        val partial = idle.copy(rows = listOf(DictationLiveRows.Row(null, LocalCaptionPreview.View("", "actual"))))
        assertFalse(partial.showProgressSlot())
        assertEquals("live:unclassified", partial.displayRows().single().key)
        assertFalse(idle.copy(captureActive = false).showProgressSlot())
        assertEquals("(속기 중)…", DictationChatPresentation.pending(DictationLiveProgress.decoding(1600)).text)
        assertEquals("(대기 중)…", DictationChatPresentation.pending(DictationLiveProgress.unclassified("")).text)
    }

    @Test fun sourceTaggedTokensAndTextUpdateOnlyTheirOwnCurrentRows() {
        val empty = LocalCaptionPreview.View("", "")
        val a = DictationLiveRows.Row("actual-a", empty, DictationLiveProgress.collecting(5, "▁"))
        val b = DictationLiveRows.Row("actual-b", LocalCaptionPreview.View("", "second"),
            DictationLiveProgress.collecting(5, "▃"))
        val unknown = DictationLiveRows.Row(null, empty, DictationLiveProgress.unclassified("▄"))
        val bad = DictationLiveRows.Row(" ", empty, DictationLiveProgress.collecting(5, "▂"))
        val snapshot = DictationLiveRows.Snapshot(listOf(a,b,unknown,bad), null, captureActive = true)
        val rows = snapshot.displayRows()
        assertEquals(listOf("live:source:actual-a", "live:source:actual-b", "live:unclassified"), rows.map { it.key })
        assertEquals("AQ", DictationChatPresentation.pending(rows[0].displayProgress()).text)
        assertNull(rows[1].displayProgress())
        assertEquals("second", DictationChatPresentation.live(rows[1]).text)
        assertEquals("BA", DictationChatPresentation.pending(rows[2].displayProgress()).text)
        assertFalse(snapshot.showProgressSlot()) // unassigned is explicit, never a second guessed source
        val changedA = a.copy(progress = DictationLiveProgress.collecting(10, "▁▂"))
        val next = snapshot.copy(rows = listOf(a,b,unknown,changedA)).displayRows()
        assertEquals(rows.map { it.key }, next.map { it.key })
        assertEquals("AQI", DictationChatPresentation.pending(next[0].displayProgress()).text)
        assertEquals(rows[1], next[1])
        assertEquals(rows[2], next[2])
        val textA = changedA.copy(view = LocalCaptionPreview.View("", "first"))
        val tokensB = b.copy(view = empty)
        val overlap = snapshot.copy(rows = listOf(textA,tokensB,unknown)).displayRows()
        assertEquals(rows.map { it.key }, overlap.map { it.key })
        assertNull(overlap[0].displayProgress())
        assertEquals("Aw", DictationChatPresentation.pending(overlap[1].displayProgress()).text)
        // A replacement/current-only producer snapshot is not a cache of a revoked route.
        assertTrue(snapshot.copy(rows = emptyList(), captureActive = false).displayRows().isEmpty())
        val newer = DictationLiveRows.Snapshot(listOf(b.copy(view = empty, progress = null)), null, false)
        assertTrue(newer.displayRows().isEmpty())
        assertFalse(newer.showProgressSlot())
    }

    @Test fun sourceLocalEndIsExplicitAndEmptyChunkDoesNotFinishOtherRows() {
        val empty = LocalCaptionPreview.View("", "")
        val active = DictationLiveRows.SourceState.ACTIVE
        val ended = DictationLiveRows.SourceState.ENDED
        val a = DictationLiveRows.Row("actual-a", empty, DictationLiveProgress.collecting(5, "▁"), active)
        val b = DictationLiveRows.Row("actual-b", empty, DictationLiveProgress.collecting(5, "▃"), active)
        val first = DictationLiveRows.project(listOf(a,b))
        val gap = DictationLiveRows.project(listOf(a.copy(progress = null), b))
        assertEquals(first.map { it.key }, gap.map { it.key })
        assertTrue(gap[0].showProgress())
        assertEquals("(대기 중)…", DictationChatPresentation.pending(gap[0].displayProgress()).text)
        val nextChunk = a.copy(view = LocalCaptionPreview.View("", "first continued"))
        assertEquals(first.map { it.key }, DictationLiveRows.project(listOf(nextChunk,b)).map { it.key })
        val endA = DictationLiveRows.project(listOf(nextChunk.copy(sourceState = ended), b))
        assertEquals(listOf(b), endA)
        val replaced = DictationLiveRows.Snapshot(emptyList(), null, false)
        assertTrue(replaced.displayRows().isEmpty())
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
