package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LiveWindowAsrTest {
    private var clock = 0L
    private val waiting = ArrayDeque<Runnable>()
    private val reads = mutableListOf<Int>()
    private fun tok(vararg t: Pair<Float, String>) = t.map { StreamingAsr.Token(it.first, it.second) }
    private fun List<StreamingAsr.Token>.text() = joinToString("") { it.text }

    private fun asr(cost: Long = 0, worker: Executor = Executor { waiting.add(it) }, answer: (ShortArray, Int) -> List<StreamingAsr.Token>) =
        LiveWindowAsr({ pcm, n -> reads.add(n); clock += cost; answer(pcm, n) }, worker) { clock }

    /** 20 ms frames; the first five are quiet, so what follows stands out. */
    private fun LiveWindowAsr.speak(frames: Int, from: Int = 0, work: Boolean = true, level: Int = 1000): List<StreamingAsr.Token> {
        var last = emptyList<StreamingAsr.Token>()
        for (i in from until from + frames) {
            val pcm = ShortArray(FRAME) { if (i < 5) 10 else level.toShort() }
            clock += 20
            last = feed(pcm, 0, FRAME)
            if (work) while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
        return last
    }

    @Test fun aFinishThatTimesOutBeforeTheLastReadReportsIncomplete() {
        val queued = ArrayDeque<Runnable>()
        // Real clock: finish() waits FINISH_MS = 250 ms for the queued read that never runs.
        val a = LiveWindowAsr({ _, _ -> tok(0f to "가") }, Executor { queued.add(it) })
        repeat(5) { a.feed(ShortArray(FRAME) { 10 }, 0, FRAME) }
        repeat(30) { a.feed(ShortArray(FRAME) { 1000 }, 0, FRAME) }
        assertEquals(1, queued.size)
        a.finish { }
        assertFalse(a.finishComplete)
        a.reset()
        assertTrue(a.finishComplete)
    }

    @Test fun wordsGrowWhileTheVoiceIsStillRunning() {
        val a = asr { _, n -> tok(0f to "가", 0.5f to " 나").take(if (n < 16_000) 1 else 2) }
        assertTrue(a.speak(29).isEmpty())
        assertEquals("가", a.speak(5, 29).text())
        assertEquals("가 나", a.speak(40, 34).text())
        assertTrue("reads are at least 300 ms apart", reads.zipWithNext().all { (x, y) -> y - x >= 4800 })
    }

    @Test fun feedNeverRunsTheModelItself() {
        val a = asr { _, _ -> tok(0f to "가") }
        assertTrue(a.speak(60, work = false).isEmpty())
        assertTrue(reads.isEmpty())
        assertEquals("one read at a time", 1, waiting.size)
    }

    @Test fun aSlowModelReadsLessOften() {
        val a = asr(cost = 900) { _, _ -> tok(0f to "가") }
        a.speak(200)
        assertTrue("$reads", reads.size in 2..5)
    }

    @Test fun soundThatNeverStandsOutIsNotRead() {
        val a = asr { _, _ -> tok(0f to "헛것") }
        repeat(200) { clock += 20; a.feed(ShortArray(FRAME) { 300 }, 0, FRAME) }
        assertTrue(a.finish().isEmpty())
        assertTrue(reads.isEmpty() && waiting.isEmpty())
    }

    @Test fun anAnswerOfTheLastUtteranceNeverShowsInTheNext() {
        val a = asr { _, _ -> tok(0f to "옛말") }
        a.speak(40, work = false)
        a.reset()
        waiting.removeFirst().run()
        assertTrue(a.speak(20).isEmpty())
    }

    @Test fun aSlowReadOfOneUtteranceNeverSilencesTheNext() {
        var cost = 8_000L
        val a = asr { _, _ -> clock += cost; tok(0f to "말") }
        a.speak(40)
        a.reset()
        cost = 0
        assertEquals("말", a.speak(40).text())
    }

    @Test fun aLateReadOfTheLastUtteranceNeverSilencesTheNext() {
        var cost = 8_000L
        val a = asr { _, _ -> clock += cost; tok(0f to "말") }
        a.speak(40, work = false)
        a.reset()
        waiting.removeFirst().run()
        cost = 0
        assertEquals("말", a.speak(40).text())
    }

    @Test fun oneSlowReadPausesTheWordsForASecondAtMost() {
        var cost = 8_000L
        val a = asr { _, n -> clock += cost; cost = 0; tok(0f to "말$n") }
        val first = a.speak(40).text()
        assertNotEquals(first, a.speak(60, 40).text())
    }

    @Test fun aBlankAnswerKeepsTheWords() {
        val a = asr { _, n -> if (n < 16_000) tok(0f to "가") else emptyList() }
        assertEquals("가", a.speak(100).text())
        assertTrue(reads.size > 2)
    }

    @Test fun theLastMarkComesWhenTheVoiceRestsAndNotInsideRunningSpeech() {
        // a new syllable every 0.2 s for 1.2 s, then quiet; every read ends in a mark
        val a = asr { _, n -> (0 until minOf(6, n / 3200)).map { StreamingAsr.Token(it * 0.2f, "가") } + tok(n / 16_000f to "\u3002") }
        assertEquals("가가가가가가", a.speak(75).text()) // 1.5 s heard, last syllable at 1.0 s
        assertEquals("가가가가가가.", a.speak(30, 75).text())
    }

    @Test fun marksInsideTheSentenceStayAndMarksAloneAreNoWords() {
        val a = asr { _, n -> if (n < 16_000) tok(0.1f to "。") else tok(0f to "네", 0.1f to ",", 0.9f to " 좋아요", 1f to "!") }
        assertTrue(a.speak(40).isEmpty())
        assertEquals("네, 좋아요", a.speak(30, 40).text())
    }

    @Test fun aLongUtteranceKeepsEveryWordOnceWhileReadsStayShort() {
        // one syllable-word every half second; the sample value names the word, so a cut clip is read as what it holds
        var spoken = 0
        val a = asr { pcm, n ->
            val out = mutableListOf<StreamingAsr.Token>()
            var i = 0
            while (i < n) {
                val v = pcm[i].toInt()
                if (v >= 1000 && (i == 0 || pcm[i - 1].toInt() != v)) out.add(StreamingAsr.Token(i / 16_000f, (if (out.isEmpty()) "" else " ") + "w" + (v - 1000)))
                i++
            }
            out
        }
        var last = emptyList<StreamingAsr.Token>()
        for (i in 0 until 900) {
            val word = i / 25
            // each word ends in a short pause, so the cut just before a word holds none of the one before
            val value = if (i < 5 || i % 25 >= 20) 10 else 1000 + word
            clock += 20
            last = a.feed(ShortArray(FRAME) { value.toShort() }, 0, FRAME)
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
            spoken = word
        }
        val words = last.text().split(" ")
        assertEquals((0 until words.size).map { "w$it" }, words)
        assertTrue(words.size >= spoken)
        assertTrue("longest read ${reads.max()}", reads.max() <= LiveWindowAsr.WINDOW + 16_000)
        last.forEachIndexed { k, t -> assertEquals(k * 0.5f, t.startSeconds, 0.12f) }
    }

    @Test fun theEndReadsWhatWasNotReadYet() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val real = LiveWindowAsr({ _, n -> tok(0f to "끝$n") }, pool)
            for (i in 0 until 26) real.feed(ShortArray(FRAME) { if (i < 5) 10 else 1000 }, 0, FRAME)
            assertEquals("끝${26 * FRAME}", real.finish().text())
        } finally { pool.shutdownNow() }
    }

    @Test fun aReadSlowerThanTheEndHandsItsWordsOverOnceAndNeverToTheNextUtterance() {
        val pool = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val told = java.util.Collections.synchronizedList(mutableListOf<String>())
        val done = CountDownLatch(1)
        try {
            val real = LiveWindowAsr({ _, _ -> gate.await(10, TimeUnit.SECONDS); tok(0f to "늦은", 0.4f to " 말", 0.5f to ".") }, pool)
            for (i in 0 until 40) real.feed(ShortArray(FRAME) { if (i < 5) 10 else 1000 }, 0, FRAME)
            assertTrue(real.finish { told.add(it.text()); done.countDown() }.isEmpty())
            real.reset()
            gate.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(real.feed(ShortArray(FRAME) { 10 }, 0, FRAME).isEmpty())
            for (i in 0 until 40) real.feed(ShortArray(FRAME) { if (i < 5) 10 else 1000 }, 0, FRAME)
            real.finish()
            assertEquals(listOf("늦은 말."), told.toList())
        } finally { gate.countDown(); pool.shutdownNow() }
    }

    @Test fun theEndNeverWaitsLongForASlowModel() {
        val pool = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        try {
            val real = LiveWindowAsr({ _, _ -> gate.await(10, TimeUnit.SECONDS); tok(0f to "늦음") }, pool)
            for (i in 0 until 40) real.feed(ShortArray(FRAME) { if (i < 5) 10 else 1000 }, 0, FRAME)
            val began = System.nanoTime()
            assertTrue(real.finish().isEmpty())
            assertTrue((System.nanoTime() - began) / 1_000_000 in 200..2000)
        } finally { gate.countDown(); pool.shutdownNow() }
    }

    @Test fun aFailureReachesTheCallerOnce() {
        val a = asr { _, _ -> error("native") }
        assertThrows(IllegalStateException::class.java) { a.speak(60) }
        a.reset()
        assertTrue(a.speak(20).isEmpty())
    }

    private companion object { const val FRAME = 320 }
}
