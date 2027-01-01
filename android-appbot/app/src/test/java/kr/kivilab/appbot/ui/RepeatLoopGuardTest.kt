package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A bounded single-pass final decode that only repeats a phrase gives no text, so the sentence keeps its live words
 * (what the engine's own re-read used to do); an unbounded decode keeps its text and its fold. Synthetic frames only. */
class RepeatLoopGuardTest {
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
    /** A streaming engine that shows the value of the first frame it heard in this utterance. */
    private class Live : LiveWordStream {
        private var first = 0
        override fun begin(): Boolean { first = 0; return true }
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
            if (first != 0 || pcm[offset].toInt() == 0) return null
            first = pcm[offset].toInt()
            return OfflineDictationPipeline.Observation.Partial("live$first")
        }
        override val failed = false
        override fun reset() {}
    }
    private class Fixture(words: Boolean, private val text: String) : AutoCloseable {
        val stats = DictationLiveStats().also { it.start() }
        val rows = mutableListOf<String>()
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
            }, { _, _ -> OfflineDictationPipeline.Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW) },
                null, liveStream = if (words) Live() else null, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = { key -> finals.incrementAndGet(); presentation.release(key) },
            onSubmitted = stats::submitted, onReason = stats::reason, liveTextNow = presentation::waitingText)
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        private fun screen(): List<String> {
            graph.advance()
            presentation.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
            return (presentation.held().map { it.second } + listOfNotNull(presentation.current()?.row()))
                .map { it.view.stable + it.view.tentative }
        }
        private fun screenUntil(done: (List<String>) -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done(screen())) { check(System.nanoTime() < deadline); Thread.sleep(1) }
        }
        private fun advanceUntil(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done()) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        /** A sentence with live words on screen: ends it and waits until its final left the queue. */
        fun endedWithLiveWords(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            screenUntil { it == listOf("live$value") }
            repeat(32) { source.frames.add(0) }
            advanceUntil { finals.get() == 1 }
        }
        fun endedAndFinished(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
            advanceUntil { finals.get() == 1 }
        }
        override fun close() { graph.close() }
    }

    private val loop = "안녕하세요 안녕하세요 안녕하세요"

    @Test fun aWholeLoopAndALoopInsideASentenceAreLoops() {
        assertTrue(hasRepeatLoop(loop, 1_000))
        assertTrue(hasRepeatLoop("오늘 $loop", 1_000)) // a normal word before the loop
        assertTrue(hasRepeatLoop("$loop 그리고 안녕하세요 안녕하세요 안녕하세요", 1_000)) // loop after other words too
        assertTrue(hasRepeatLoop("안녕하세요안녕하세요안녕하세요", 1_000)) // no spaces
    }

    @Test fun fiveCopiesOfAPhraseAreALoopWhateverTheSpeed() {
        // 17.4 s of audio, a normal sentence of more than 12 letters before the loop: only the copy count can tell it.
        val longAudio = 17_400L
        val words = "오늘 날씨가 정말 좋네요 그리고 저녁에는 산책을 합니다"
        assertTrue(hasRepeatLoop("$words ${List(5) { "안녕하세요" }.joinToString(" ")}", longAudio))
        assertTrue(hasRepeatLoop("$words ${List(5) { "감사합니다" }.joinToString(" ")}", longAudio))
        // Four copies stay under the count and are too slow over 17.4 s: not a loop.
        assertFalse(hasRepeatLoop("$words ${List(4) { "안녕하세요" }.joinToString(" ")}", longAudio))
        // Five copies without spaces are the same run.
        assertTrue(hasRepeatLoop("$words ${List(5) { "안녕하세요" }.joinToString("")}", longAudio))
    }

    @Test fun aRepeatCutAtTheEndIsALoop() {
        assertTrue(hasRepeatLoop("안녕하세요 안녕하세요 안녕하", 1_000)) // two copies and a cut third
        assertTrue(hasRepeatLoop("안녕하세요 안녕하세요 안녕하세요 안녕하", 1_000))
        assertTrue(hasRepeatLoop("오늘 안녕하세요 안녕하세요 안녕하세요 안녕하", 500))
        assertTrue(hasRepeatLoop("안녕하세요안녕하세요안녕하", 1_000)) // the same without spaces
        assertTrue(hasRepeatLoop("오늘 안녕하세요안녕하세요안녕하", 1_000)) // cut repeat inside one token
        assertFalse(hasRepeatLoop("안녕하세요 안녕하세요 안녕하세요", 5_000)) // slower than a person can say it
    }

    @Test fun aRepeatInsideOneTokenIsALoop() {
        assertTrue(hasRepeatLoop("오늘 안녕하세요안녕하세요안녕하세요", 1_000))
        assertTrue(hasRepeatLoop("오늘 감사합니다감사합니다감사합니다감사합니다감사합니다", 17_400)) // five copies in one token
        assertFalse(hasRepeatLoop("오늘 안녕하세요안녕하세요", 1_000)) // twice is not a loop
    }

    @Test fun aSentenceDeliberatelySaidThreeTimesIsNotALoop() {
        assertFalse(hasRepeatLoop("안녕하세요 안녕하세요 안녕하세요", 5_000))
        assertFalse(hasRepeatLoop("감사합니다 감사합니다 감사합니다", 4_000))
        assertFalse(hasRepeatLoop("안녕하세요안녕하세요안녕하세요", 5_000))
    }

    @Test fun sentencesRepliesAndNumbersAreNotLoops() {
        assertFalse(hasRepeatLoop("오늘 날씨가 좋다", 500))
        assertFalse(hasRepeatLoop("음 그건 아니야", 500))
        assertFalse(hasRepeatLoop("네 네 네 네 네 네", 1_000)) // one-letter phrase is never a loop
        assertFalse(hasRepeatLoop("121212 121212 121212", 500)) // digits are kept
        assertFalse(hasRepeatLoop("10 10 10", 500))
        assertFalse(hasRepeatLoop(loop, 0))
        assertFalse(hasRepeatLoop(loop, null))
        assertFalse(hasRepeatLoop("", 500))
    }

    @Test fun aBoundedDecodeThatOnlyRepeatsKeepsTheLiveWords() {
        Fixture(words = true, text = loop).use { f ->
            f.endedWithLiveWords(100)
            assertEquals(listOf("live100"), f.rows) // the bounded single pass gives no text: live words stay
            val s = f.stats.snapshot()
            assertEquals(1L, s.fromLiveDecodeNull)
            assertEquals(0L, s.finalLimitHits)
            assertEquals(0L, s.finals)
            assertEquals(1L, s.finalsFromLive)
        }
    }

    @Test fun aBoundedDecodeWithoutARepeatIsKept() {
        Fixture(words = true, text = "오늘 날씨가 좋다").use { f ->
            f.endedWithLiveWords(100)
            assertEquals(listOf("오늘 날씨가 좋다"), f.rows)
            assertEquals(0L, f.stats.snapshot().fromLiveDecodeNull)
            assertEquals(1L, f.stats.snapshot().finals)
        }
    }

    @Test fun anUnboundedDecodeKeepsItsTextAndIsFolded() {
        Fixture(words = false, text = loop).use { f ->
            f.endedAndFinished(100)
            assertEquals(listOf("안녕하세요"), f.rows) // no time limit: the re-read ladder stays, the fold still applies
            assertEquals(0L, f.stats.snapshot().fromLiveDecodeNull)
            assertEquals(1L, f.stats.snapshot().finals)
        }
    }
}
