package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A slow final decode runs beside the frame worker: live words continue and sentence order is kept. */
class AsyncFinalDecodeTest {
    /** Each queued value is one 20 ms frame; non-zero means speech. */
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
    private class Fixture : AutoCloseable {
        val rows = mutableListOf<Pair<Long, String>>()
        val results = OfflineDictationResults({ _, sequence, _, text, _ ->
            rows.add(sequence to text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        /** The first decode stands for a 10 s final: it finishes only when the test releases it. */
        val release = CountDownLatch(1)
        val decodes = AtomicInteger()
        val pcm = ConcurrentLinkedQueue<ShortArray>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                pcm.add(audio)
                val value = audio.take(count).first { it.toInt() != 0 }
                if (decodes.incrementAndGet() == 1) check(release.await(10, TimeUnit.SECONDS))
                OfflineDictationPipeline.Observation.Endpoint("final$value", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
            }, null, liveStream = Live(), deferFinals = true),
            asynchronousCapture = true, asyncFinals = true)
        fun sentence(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
        }
        fun preview() = graph.currentPreview()?.let { it.stable + it.tentative }
        fun advanceUntil(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!done()) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        override fun close() { release.countDown(); graph.close() }
    }

    @Test fun slowFinalDoesNotDelayTheNextLiveWordAndOrderIsKept() = Fixture().use { f ->
        f.sentence(100)
        f.advanceUntil { f.decodes.get() == 1 }
        repeat(10) { f.source.frames.add(200) }
        f.advanceUntil { f.preview() == "live200" } // while the first final is still decoding
        assertEquals(1L, f.release.count)
        assertTrue(f.rows.isEmpty())
        assertTrue(!f.graph.canPreviewNow()) // the Whisper preview never waits on the busy decoder
        repeat(32) { f.source.frames.add(0) }
        repeat(100) { f.graph.advance() }
        assertTrue(f.rows.isEmpty()) // the second sentence cannot pass the first
        f.release.countDown()
        f.advanceUntil { f.rows.size == 2 }
        assertEquals(listOf("final100", "final200"), f.rows.map { it.second })
        assertTrue(f.rows[0].first < f.rows[1].first)
        assertTrue(f.pcm.all { audio -> audio.all { it.toInt() == 0 } })
    }

    @Test fun stopWhileDecodingArchivesNothingAndWipesAudio() {
        val f = Fixture()
        f.sentence(100)
        f.advanceUntil { f.decodes.get() == 1 }
        f.sentence(200)
        repeat(200) { f.graph.advance() }
        f.graph.requestStop()
        f.close()
        assertTrue(f.rows.isEmpty())
        assertEquals(1, f.decodes.get()) // the queued sentence was never decoded
        assertTrue(f.pcm.all { audio -> audio.all { it.toInt() == 0 } })
    }

    @Test fun waitingFinalsAreBoundedAndNoneIsDropped() = Fixture().use { f ->
        val last = DictationFinalQueue.CAPACITY + 2
        for (i in 1..last) f.sentence(i * 100)
        Thread { Thread.sleep(300); f.release.countDown() }.start()
        f.advanceUntil { f.rows.size == last }
        assertEquals((1..last).map { "final${it * 100}" }, f.rows.map { it.second })
    }
}
