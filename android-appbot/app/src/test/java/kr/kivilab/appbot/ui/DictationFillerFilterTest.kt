package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A filler-only single word ("음", "- 음.", "어어") starts a filler line and later fillers join that filler line
 * with ", "; a normal sentence is never changed, short replies and commands stay their own lines.
 * Synthetic frames only; no microphone, model or archive is opened. */
class DictationFillerFilterTest {
    private class Source : LocalPcmCapture.Source {
        val frames = ConcurrentLinkedQueue<Short>()
        override val needsRestart = false
        override fun restartAfterDiscontinuity() = false
        override fun activeDeviceId(): Int? = 1
        override fun read(buffer: ShortArray): Int {
            val sample = frames.poll() ?: return 0
            buffer.fill(sample)
            return buffer.size
        }
        override fun close() {}
    }
    /** Live words of the sentence, fixed for the test. */
    private class Live(words: List<LiveWord>) : LiveWordStream {
        private val words = words
        private var shown = false
        override fun begin(): Boolean { shown = false; return true }
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
            if (shown || pcm[offset].toInt() == 0) return null
            shown = true
            return OfflineDictationPipeline.Observation.Partial(words.joinToString(" ") { it.text }, words)
        }
        override val failed = false
        override fun reset() {}
    }
    private data class Row(val session: String, val sequence: Long, val spokenAt: Long, val text: String)
    /** In-memory archive with the same filler-join rule as the private archive: only a previous filler line of the same
     * session is extended. */
    private class Fixture(private val live: List<LiveWord>?, private val decodeAs: (Short) -> OfflineDictationPipeline.Observation) : AutoCloseable {
        val stats = DictationLiveStats().also { it.start() }
        val rows = mutableListOf<Row>()
        val sink = object : OfflineDictationResults.Sink {
            override fun appendFinal(sessionId: String, sequence: Long, spokenAt: Long, text: String, imeEligible: Boolean): OfflineDictationResults.Write {
                rows.add(Row(sessionId, sequence, spokenAt, text)); return OfflineDictationResults.Write.INSERTED
            }
            override fun appendFiller(sessionId: String, sequence: Long, spokenAt: Long, filler: String, imeEligible: Boolean): OfflineDictationResults.FillerWrite {
                val last = rows.lastOrNull()
                val merged = last?.let {
                    DictationFillerFilter.mergedLine(it.text, filler, spokenAt - it.spokenAt, sameSession = it.session == sessionId)
                }
                if (last != null && merged != null) {
                    rows[rows.lastIndex] = last.copy(text = merged)
                    return OfflineDictationResults.FillerWrite(OfflineDictationResults.Write.INSERTED, merged = true)
                }
                rows.add(Row(sessionId, sequence, spokenAt, filler))
                return OfflineDictationResults.FillerWrite(OfflineDictationResults.Write.INSERTED)
            }
        }
        val results = OfflineDictationResults(sink)
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        val finals = AtomicInteger()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                val value = audio.take(count).first { it.toInt() != 0 }
                decodeAs(value)
            }, null, liveStream = live?.let { Live(it) }, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) },
            onSubmitted = stats::submitted, onReason = stats::reason, liveTextNow = presentation::waitingText)
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        private fun advanceUntil(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done()) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        /** Ten 20 ms speech frames, then the 32 quiet frames that end the sentence; waits for its final. */
        fun say(value: Int, expected: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
            advanceUntil { finals.get() == expected }
        }
        fun counters(): JSONObject = DictationLiveReport.json(DictationLiveReport.Inputs(
            DictationLiveReport.Model(null, 1, 1, true), true, true, null, DictationBacklogMonitor.Level.KEEPING_UP, false,
            stats.snapshot(), emptyList(), 1, 0L)) { 1L }.getJSONObject("counters")
        override fun close() { graph.close() }
    }

    private fun endpoint(text: String) =
        OfflineDictationPipeline.Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW)

    @Test fun fillerOnlyLineNormalizesEdgeMarksAndJoinsEveryFillerWord() {
        assertEquals("음", DictationFillerFilter.fillerOnlyLine("- 음."))
        assertEquals("음", DictationFillerFilter.fillerOnlyLine("음..."))
        assertEquals("음", DictationFillerFilter.fillerOnlyLine("~음~"))
        assertEquals("어어", DictationFillerFilter.fillerOnlyLine("어어"))
        assertEquals("음음", DictationFillerFilter.fillerOnlyLine("음음"))
        assertEquals("아", DictationFillerFilter.fillerOnlyLine(" 아, "))
        assertEquals("그", DictationFillerFilter.fillerOnlyLine("그."))
        assertEquals("음, 어", DictationFillerFilter.fillerOnlyLine("음 어"))
        assertEquals("음, 어", DictationFillerFilter.fillerOnlyLine("음, 어"))
        assertEquals(null, DictationFillerFilter.fillerOnlyLine(""))
        assertEquals(null, DictationFillerFilter.fillerOnlyLine("음 그건 아니야"))
    }

    @Test fun repliesCommandsAndSentencesAreNeverFillerOnly() {
        val notFiller = listOf("네", "예", "아니", "아니요", "응", "응.", "해", "고", "ㄱ", "멈춰", "취소", "좋아", "싫어",
            "오케이", "확인", "네.", "확인.", "훈련", "으아...", "음 그건 아니야", "그 사람이 왔다",
            "어... 잘 모르겠어", "음 음 그렇구나", "(음악)", "그, 그리고", "아 진짜")
        for (text in notFiller) assertNull(text, DictationFillerFilter.fillerOnlyLine(text))
    }

    @Test fun aFillerLineJoinsOnlyAFillerLineWithinTheGapAndLengthLimits() {
        assertEquals("음, 어", DictationFillerFilter.mergedLine("음", "어", 3_000))
        assertEquals("음, 어, 흠", DictationFillerFilter.mergedLine("음, 어", "흠", 9_999))
        assertNull(DictationFillerFilter.mergedLine("음", "어", 10_001)) // gap over 10 s -> a new line
        assertNull(DictationFillerFilter.mergedLine("음", "어", -1))
        assertNull(DictationFillerFilter.mergedLine("오늘 날씨가 좋다", "음", 1_000)) // a normal sentence is never extended
        assertNull(DictationFillerFilter.mergedLine("네", "음", 1_000))
        assertNull(DictationFillerFilter.mergedLine("네, 음", "어", 1_000)) // not a filler-only line
        assertNull(DictationFillerFilter.mergedLine("음", "어", 1_000, sameSession = false)) // another capture session
        // 33 fillers = 97 chars; joining "어" makes 100 (allowed), the 34th filler line (100 chars) starts a new line.
        val line33 = List(33) { "음" }.joinToString(", ")
        assertTrue(line33.length == 97)
        assertEquals("$line33, 어", DictationFillerFilter.mergedLine(line33, "어", 1_000))
        val line34 = line33 + ", 어"
        assertTrue(line34.length == 100)
        assertNull(DictationFillerFilter.mergedLine(line34, "흠", 1_000))
        assertNull(DictationFillerFilter.mergedLine(line33, "어어", 1_000)) // 97 + 2 + 2 = 101 chars
    }

    @Test fun consecutiveFillersMergeIntoOneFillerLine() {
        Fixture(null) { value -> when (value.toInt()) {
            100 -> endpoint("- 음.")
            200 -> endpoint("어")
            else -> endpoint("흠.")
        } }.use { f ->
            f.say(100, 1); f.say(200, 2); f.say(300, 3)
            assertEquals(listOf("음, 어, 흠"), f.rows.map { it.text })
            val s = f.stats.snapshot()
            assertEquals(2L, s.mergedFiller) // the 2nd and 3rd filler joined the first's line
            assertEquals(1L, s.finals) // one sentence line was saved
            assertEquals(0L, s.droppedClips)
            val c = f.counters()
            assertEquals(2L, c.getLong("merged_filler"))
            assertEquals(1L, c.getLong("finals"))
            assertEquals(2L, c.getJSONObject("reason_threads").getJSONObject("archive").getLong("merged_filler"))
            assertFalse(c.getJSONObject("reason_threads").getJSONObject("final_queue").has("merged_filler"))
        }
    }

    @Test fun aNormalSentenceIsUntouchedAndAFillerAfterItStartsItsOwnLine() {
        Fixture(null) { value ->
            if (value.toInt() == 100) endpoint("오늘 날씨가 좋다") else endpoint("- 음.")
        }.use { f ->
            f.say(100, 1); f.say(200, 2)
            assertEquals(listOf("오늘 날씨가 좋다", "음"), f.rows.map { it.text })
            assertEquals(0L, f.stats.snapshot().mergedFiller)
            assertEquals(2L, f.stats.snapshot().finals)
        }
    }

    @Test fun aFillerLineDoesNotJoinAcrossANormalSentence() {
        Fixture(null) { value -> when (value.toInt()) {
            100 -> endpoint("음")
            200 -> endpoint("오늘 날씨가 좋다")
            else -> endpoint("어")
        } }.use { f ->
            f.say(100, 1); f.say(200, 2); f.say(300, 3)
            assertEquals(listOf("음", "오늘 날씨가 좋다", "어"), f.rows.map { it.text })
            assertEquals(0L, f.stats.snapshot().mergedFiller)
            assertEquals(3L, f.stats.snapshot().finals)
        }
    }

    @Test fun aWhitelistedReplyOrCommandIsKeptAsItsOwnLineAfterAFillerLine() {
        Fixture(null) { value -> when (value.toInt()) {
            100 -> endpoint("음")
            200 -> endpoint("네.")
            else -> endpoint("어")
        } }.use { f ->
            f.say(100, 1); f.say(200, 2); f.say(300, 3)
            assertEquals(listOf("음", "네.", "어"), f.rows.map { it.text })
            assertEquals(0L, f.stats.snapshot().mergedFiller)
        }
    }

    @Test fun aFillerFromLiveWordsMergesIntoTheSameFillerLine() {
        Fixture(listOf(LiveWord("음", true))) { OfflineDictationPipeline.Observation.Discard }.use { f ->
            f.say(100, 1)
            assertEquals(listOf("음"), f.rows.map { it.text })
            assertEquals(1L, f.stats.snapshot().finalsFromLive)
            assertEquals(0L, f.stats.snapshot().mergedFiller)
        }
    }

    @Test fun fillersFromAnotherSessionInsideTheGapStayOnTheirOwnRows() {
        Fixture(null) { endpoint("음") }.use { f ->
            // Session A ends with a filler line at t=1,000 ms; session B's first filler arrives 3 s later.
            assertEquals(OfflineDictationResults.Write.INSERTED, f.sink.appendFinal("session-A", 0, 1_000, "음", false))
            val second = f.sink.appendFiller("session-B", 0, 4_000, "어", false)
            assertEquals(false, second.merged)
            assertEquals(listOf("session-A" to "음", "session-B" to "어"), f.rows.map { it.session to it.text })
            // A later filler of session B joins B's own line, not A's.
            val third = f.sink.appendFiller("session-B", 1, 5_000, "흠", false)
            assertEquals(true, third.merged)
            assertEquals(listOf("session-A" to "음", "session-B" to "어, 흠"), f.rows.map { it.session to it.text })
        }
    }
}
