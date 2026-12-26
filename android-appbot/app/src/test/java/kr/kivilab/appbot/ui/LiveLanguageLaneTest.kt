package kr.kivilab.appbot.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Language lanes: one recognizer instance per language, each on its own thread, merged per word by time. */
class LiveLanguageLaneTest {
    private fun tok(vararg pairs: Pair<Float, String>) = pairs.map { StreamingAsr.Token(it.first, it.second) }

    /** Decoder state is its own: tokens come from the utterance marks (first sample) heard since the last reset. */
    private class Fake(private val name: String, private val start: Float = 0f, private val gate: CountDownLatch? = null) : StreamingAsr {
        @Volatile var fed = 0
        val threads: MutableSet<Thread> = java.util.Collections.synchronizedSet(HashSet<Thread>())
        private val marks = LinkedHashSet<Int>()
        val entered = CountDownLatch(1)
        override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> {
            threads.add(Thread.currentThread())
            entered.countDown()
            gate?.await(10, TimeUnit.SECONDS)
            marks.add(pcm[offset].toInt())
            fed++
            return listOf(StreamingAsr.Token(start, " $name${marks.joinToString("")}"))
        }
        override fun reset() { threads.add(Thread.currentThread()); marks.clear() }
    }

    private fun frame(mark: Int = 1) = ShortArray(320) { mark.toShort() }

    /** Feeds frames until the merged text is [text]; every call returns at once, so this only waits for lane threads. */
    private fun until(stream: LiveWordStream, text: String, mark: Int = 1): List<String> {
        val seen = ArrayList<String>()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            stream.frame(frame(mark), 0, 320, null)?.let { seen.add(it.text) }
            if (seen.lastOrNull() == text) return seen
            Thread.sleep(2)
        }
        throw AssertionError("never showed '$text', saw $seen")
    }

    private fun lanes(ko: StreamingAsr?, en: StreamingAsr?, maxQueued: Int = 500) =
        StreamingLiveWords(maxQueuedFrames = maxQueued) { if (it == LiveLanguage.KOREAN) ko else en }

    @Test fun twoLanesDecodeOnTwoThreadsWithSeparateState() {
        val ko = Fake("ko")
        val en = Fake("en", start = 0.5f)
        val stream = lanes(ko, en)
        assertTrue(stream.begin())
        until(stream, "ko1 en1")
        stream.reset()
        assertEquals(1, ko.threads.size)
        assertEquals(1, en.threads.size)
        assertNotEquals(ko.threads.single(), en.threads.single())
        assertFalse(Thread.currentThread() in ko.threads + en.threads)
    }

    @Test fun aSlowEnglishLaneNeverDelaysAKoreanWord() {
        val gate = CountDownLatch(1)
        val en = Fake("en", gate = gate)
        val stream = lanes(Fake("ko"), en)
        assertTrue(stream.begin())
        try {
            until(stream, "ko1")
            assertEquals(0, en.fed) // still inside its first decode
        } finally { gate.countDown(); stream.reset() }
    }

    @Test fun wordsOfTwoLanesAreMergedByStartTime() {
        val ko = object : StreamingAsr {
            override fun feed(pcm: ShortArray, offset: Int, count: Int) = tok(0f to " 하나", 0.4f to " 셋")
            override fun reset() {}
        }
        val en = object : StreamingAsr {
            override fun feed(pcm: ShortArray, offset: Int, count: Int) = tok(0.2f to " two")
            override fun reset() {}
        }
        val stream = StreamingLiveWords(thread = { Executor { task -> task.run() } }) { if (it == LiveLanguage.KOREAN) ko else en }
        assertTrue(stream.begin())
        assertEquals("하나 two 셋", stream.frame(frame(), 0, 320, null)!!.text)
    }

    @Test fun aHopelesslyBehindEnglishLaneIsDroppedAndKoreanGoesOn() {
        val gate = CountDownLatch(1)
        val en = Fake("en", gate = gate)
        val ko = Fake("ko")
        val stream = lanes(ko, en, maxQueued = 4)
        assertTrue(stream.begin())
        try {
            until(stream, "ko1")
            repeat(10) { stream.frame(frame(), 0, 320, null); Thread.sleep(5) }
            assertFalse(stream.failed)
            gate.countDown()
            until(stream, "ko12", mark = 2)
            assertTrue("the dropped lane got no more audio", en.fed <= 1)
        } finally { gate.countDown(); stream.reset() }
    }

    @Test fun aHopelesslyBehindKoreanLaneFailsSoTheFallbackPreviewTakesOver() {
        val gate = CountDownLatch(1)
        val stream = lanes(Fake("ko", gate = gate), null, maxQueued = 4)
        val whisper = mutableListOf<Int>()
        var voiced = 0
        val utterance = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = voiced++ < 200
            override fun reset() { voiced = 0 }
        }, { _, _ -> OfflineDictationPipeline.Observation.Discard }, null,
            livePreview = LiveWordPreviewCadence({ _, n -> whisper.add(n); "위스퍼" }, { true }), liveStream = stream)
        try {
            repeat(160) { utterance.acceptPcm16(frame(), 320) }
            assertTrue(whisper.isNotEmpty())
        } finally { gate.countDown(); utterance.reset() }
    }

    @Test fun withoutAKoreanEngineThereIsNoStream() {
        assertFalse(lanes(null, Fake("en")).begin())
    }

    @Test fun nothingOfAnEarlierUtteranceAppearsInTheNext() {
        val gate = CountDownLatch(1)
        val ko = Fake("ko", gate = gate)
        val stream = lanes(ko, null)
        assertTrue(stream.begin())
        repeat(5) { stream.frame(frame(1), 0, 320, null) }
        assertTrue(ko.entered.await(5, TimeUnit.SECONDS)) // utterance 1 is mid-decode
        stream.reset()
        assertTrue(stream.begin())
        assertNull(stream.frame(frame(2), 0, 320, null))
        gate.countDown()
        assertEquals(listOf("ko2"), until(stream, "ko2", mark = 2).distinct())
        stream.reset()
    }
}
