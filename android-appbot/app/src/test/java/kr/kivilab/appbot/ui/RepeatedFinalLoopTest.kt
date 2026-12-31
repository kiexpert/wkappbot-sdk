package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

/** A Whisper final that only repeats one phrase faster than a person can say it is kept once; every other final and
 * every sentence stays as decoded. Synthetic frames only; no microphone, model or archive is opened. */
class RepeatedFinalLoopTest {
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

    /** [decodeAs] is the final decode's answer for every sentence; [Fixture.rows] is the archive and [Fixture.shown] the row. */
    private class Fixture(private val decodeAs: () -> OfflineDictationPipeline.Observation) : AutoCloseable {
        val rows = mutableListOf<String>()
        val shown = mutableListOf<String>()
        val repeats = mutableListOf<Int>()
        val stats = DictationLiveStats().also { it.start() }
        val results = OfflineDictationResults({ _, _, _, text, _ ->
            rows.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        val finals = AtomicInteger()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { _, _ -> decodeAs() }, null, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) },
            onFinalText = { _, text -> shown.add(text) },
            onSubmitted = stats::submitted, onReason = stats::reason,
            onRepeatCollapsed = { count -> repeats.add(count); stats.repeatCollapsed(count) })
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        /** Speaks one sentence and advances until [finished] finals have left the queue. */
        fun sentenceUntilFinished(value: Int, finished: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (finals.get() < finished) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        override fun close() { graph.close() }
    }

    @Test fun onePhraseRepeatedByTheDecodeIsArchivedAndShownOnce() {
        Fixture { OfflineDictationPipeline.Observation.Endpoint("안녕하세요 안녕하세요 안녕하세요", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) }.use { f ->
            f.sentenceUntilFinished(100, 1)
            assertEquals(listOf("안녕하세요"), f.rows)
            assertEquals(listOf("안녕하세요"), f.shown)
            assertEquals(listOf(3), f.repeats)
            assertEquals(1, f.finals.get())
            assertEquals(1L, f.stats.snapshot().finals)
            assertEquals(1L, f.stats.snapshot().collapsedRepeatLoop)
            assertEquals(3, f.stats.snapshot().collapsedRepeatLast)
        }
    }

    @Test fun twoSentencesGiveExactlyTwoRowsEachCollapsedOnce() {
        Fixture { OfflineDictationPipeline.Observation.Endpoint("안녕하세요 안녕하세요 안녕하세요", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) }.use { f ->
            f.sentenceUntilFinished(100, 1)
            f.sentenceUntilFinished(200, 2)
            assertEquals(listOf("안녕하세요", "안녕하세요"), f.rows)
            assertEquals(2, f.finals.get())
            assertEquals(listOf(3, 3), f.repeats)
            assertEquals(2L, f.stats.snapshot().collapsedRepeatLoop)
        }
    }

    @Test fun anOrdinaryFinalIsArchivedExactlyAsDecoded() {
        Fixture { OfflineDictationPipeline.Observation.Endpoint("안녕하세요 반갑습니다", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) }.use { f ->
            f.sentenceUntilFinished(100, 1)
            assertEquals(listOf("안녕하세요 반갑습니다"), f.rows)
            assertEquals(0L, f.stats.snapshot().collapsedRepeatLoop)
            assertEquals(0, f.stats.snapshot().collapsedRepeatLast)
            assertEquals(emptyList<Int>(), f.repeats)
        }
    }

    @Test fun theSameTextIsFoldedInOneSecondAndKeptInFour() {
        // 15 syllables: 15/s is faster than a person can say, 3.75/s is an ordinary sentence.
        assertEquals("안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", 1_000))
        assertEquals("안녕하세요 안녕하세요 안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", 4_000))
        // 12 syllables/s is the line itself: above it is folded, at and below it the phrase is kept.
        assertEquals(FinalFold("안녕하세요", 3), foldRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", 1_200))
        assertEquals("안녕하세요 안녕하세요 안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", 1_250))
        // No audio length: the text is kept as decoded.
        assertEquals("안녕하세요 안녕하세요 안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", null))
        assertEquals("안녕하세요 안녕하세요 안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", 0))
    }

    @Test fun aPhraseWithADigitIsNeverFolded() {
        assertEquals("121212", collapseRepeatedFinal("121212", 100))
        assertEquals("010101", collapseRepeatedFinal("010101", 100))
        assertEquals("10 10 10", collapseRepeatedFinal("10 10 10", 100))
        assertEquals("3층 3층 3층", collapseRepeatedFinal("3층 3층 3층", 100))
    }

    @Test fun phrasesOfTwoOrMoreLettersRepeatedThreeTimesOrMoreAreFoldedWhenTooFastToBeSaid() {
        assertEquals("안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요", 1_000))
        assertEquals("안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요 안녕하세요", 1_000))
        assertEquals("오늘 날씨가 좋다", collapseRepeatedFinal("오늘 날씨가 좋다 오늘 날씨가 좋다 오늘 날씨가 좋다", 1_000))
        assertEquals("안녕하세요", collapseRepeatedFinal("  안녕하세요  안녕하세요\n안녕하세요 ", 1_000))
        assertEquals("안녕하세요.", collapseRepeatedFinal("안녕하세요. 안녕하세요. 안녕하세요.", 1_000))
        assertEquals("안녕하세요", collapseRepeatedFinal("안녕하세요, 안녕하세요, 안녕하세요.", 1_000))
        assertEquals("안녕하세요", collapseRepeatedFinal("안녕하세요안녕하세요안녕하세요", 1_000))
        // Two repeats, a single syllable and anything with a word outside the loop stay as they were said.
        assertEquals("안녕하세요 안녕하세요", collapseRepeatedFinal("안녕하세요 안녕하세요", 1_000))
        assertEquals("네 네 네", collapseRepeatedFinal("네 네 네", 100))
        assertEquals("네 네 네 네 네 네", collapseRepeatedFinal("네 네 네 네 네 네", 100)) // the shortest period decides
        assertEquals("네네네네네네", collapseRepeatedFinal("네네네네네네", 100))
        assertEquals("응 응 응 응", collapseRepeatedFinal("응 응 응 응", 100))
        // A repeat cut in the middle is not a loop this can fold.
        assertEquals("안녕하세요 안녕하세요 안녕하", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하", 1_000))
        assertEquals("안녕하세요안녕하세요안녕하", collapseRepeatedFinal("안녕하세요안녕하세요안녕하", 1_000))
        assertEquals("안녕하세요 안녕하세요 안녕하세요 반갑습니다", collapseRepeatedFinal("안녕하세요 안녕하세요 안녕하세요 반갑습니다", 1_000))
        assertEquals("안녕하세요 반갑습니다", collapseRepeatedFinal("안녕하세요 반갑습니다", 1_000))
        assertEquals("", collapseRepeatedFinal("", 1_000))
        assertEquals("   ", collapseRepeatedFinal("   ", 1_000))
    }

    @Test fun theCollapseIsCountedUnderTheArchiveThreadWithItsRepeatCount() {
        val stats = DictationLiveStats().also { it.start() }
        stats.reason(DictationLiveStats.Reason.COLLAPSED_REPEAT_LOOP)
        stats.repeatCollapsed(3)
        assertEquals(1L, stats.snapshot().collapsedRepeatLoop)
        assertEquals(1L, stats.snapshot().reason(DictationLiveStats.Reason.COLLAPSED_REPEAT_LOOP))
        assertEquals(3, stats.snapshot().collapsedRepeatLast)
        assertEquals(DictationLiveStats.ThreadTag.ARCHIVE, DictationLiveStats.Reason.COLLAPSED_REPEAT_LOOP.thread)
        stats.repeatCollapsed(0) // no repeat count: leaves the last one
        assertEquals(3, stats.snapshot().collapsedRepeatLast)
    }
}
