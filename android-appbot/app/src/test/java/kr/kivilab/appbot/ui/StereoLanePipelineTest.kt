package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

/**
 * Two-channel PCM to live-row words, from the PCM boundary on: the real channel reader, ring, capture pump, utterance framing,
 * live words and preview store. Route metadata, voice detector and recognizer are stand-ins: no microphone is proven here.
 */
class StereoLanePipelineTest {
    private val route = StereoCaptureContract.DirectRoute(1, 11, 12, "first", "second")

    /** One 20 ms frame: a common source at two gains plus, per channel, independent room noise. */
    private class Room(seed: Long) {
        private val random = java.util.Random(seed)
        fun frame(first: Double, second: Double, noise: Double = 100.0) = ShortArray(640).also { out ->
            for (i in 0 until 320) {
                val voice = random.nextGaussian()
                out[2 * i] = (voice * first + random.nextGaussian() * noise).toInt().toShort()
                out[2 * i + 1] = (voice * second + random.nextGaussian() * noise).toInt().toShort()
            }
        }
    }

    private class Source(private val route: StereoCaptureContract.DirectRoute, private val pcm: ShortArray,
        private var stereo: Boolean, private val pairsPerRead: Int) : LocalPcmCapture.Source {
        private val reader = StereoCaptureContract.Reader()
        @Volatile var at = 0
        @Volatile var rejection: StereoCaptureContract.Failure? = null
        override var needsRestart = false
            private set
        override fun activeDeviceId() = 1
        override fun frameEnergy() = if (stereo) reader.lastEnergy else null
        override fun restartAfterDiscontinuity(): Boolean { needsRestart = false; return true }
        override fun read(buffer: ShortArray): Int {
            val pairs = minOf(pairsPerRead, buffer.size, (pcm.size - at) / 2)
            if (pairs == 0) return 0
            if (!stereo) {
                for (i in 0 until pairs) buffer[i] = pcm[at + 2 * i]
                at += 2 * pairs
                return pairs
            }
            val frames = reader.read(buffer, route, { route }, { true }) { scratch, limit ->
                val count = minOf(limit, 2 * pairs)
                pcm.copyInto(scratch, 0, at, at + count)
                at += count
                count
            }
            if (frames != null) return frames
            // Same fallback as the Android source: retire the route, reopen as mono.
            rejection = reader.lastFailure
            stereo = false
            needsRestart = true
            return 0
        }
        val drained get() = at >= pcm.size
        override fun close() = reader.reset()
    }

    /** Words appear at fixed stream times; the stream starts 10 lead frames before the first voiced frame. */
    private class Asr(private val words: List<Pair<Int, String>>) : StreamingAsr {
        private var fed = 0
        override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> {
            fed++
            return words.filter { it.first < fed }.map { StreamingAsr.Token(it.first / 50f, " " + it.second) }
        }
        override fun reset() { fed = 0 }
    }

    private class Run(val words: List<LiveWord>, val rejection: StereoCaptureContract.Failure?)

    private fun run(frames: List<ShortArray>, words: List<Pair<Int, String>>, stereo: Boolean = true, pairsPerRead: Int = 320): Run {
        val pcm = ShortArray(frames.size * 640).also { all -> frames.forEachIndexed { i, f -> f.copyInto(all, i * 640) } }
        val results = OfflineDictationResults({ _, _, _, _, _ -> OfflineDictationResults.Write.INSERTED })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source(route, pcm, stereo, pairsPerRead)
        // Voiced = channel 0 clearly above the room noise.
        val detector = object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = sqrt(frame.sumOf { it.toDouble() * it } / frame.size) > 500
            override fun reset() {}
        }
        val utterance = BoundedOfflineUtterance(detector,
            { _, _ -> OfflineDictationPipeline.Observation.Discard }, null, retainLeadingAudio = true,
            liveStream = StreamingLiveWords { Asr(words) })
        var latest = emptyList<LiveWord>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true }, utterance, asynchronousCapture = true)
        graph.use {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var idle = 0
            while (idle < 30) {
                check(System.nanoTime() < deadline)
                val outcome = graph.advance()
                graph.currentPreview()?.words?.takeIf { it.isNotEmpty() }?.let { latest = it }
                if (source.drained && !graph.backlogged && outcome == OfflineDictationPipeline.Outcome.QUIET) { idle++; Thread.sleep(2) }
                else idle = 0
            }
        }
        return Run(latest, source.rejection)
    }

    private fun room() = Room(7)
    private fun Room.quiet(n: Int) = List(n) { frame(0.0, 0.0) }
    private fun Room.speech(n: Int, first: Double, second: Double) = List(n) { frame(first, second) }

    private val loud = 6000.0
    private val soft = 2000.0
    private fun threeSpeakers(r: Room) = r.quiet(15) + r.speech(20, loud, soft) + r.quiet(5) +
        r.speech(20, 4000.0, 3800.0) + r.quiet(5) + r.speech(20, soft, loud) + r.quiet(5)
    private val threeWords = listOf(10 to "a", 35 to "b", 60 to "c")

    private fun lanes(run: Run) = run.words.map { it.text to it.lane }

    @Test fun leftCentreAndRightSpeakersLandInTheirLanes() {
        for (pairs in listOf(320, 137)) { // whole and fragmented reads
            val result = run(threeSpeakers(room()), threeWords, pairsPerRead = pairs)
            assertEquals(listOf("a" to LiveWordLane.LEFT, "b" to LiveWordLane.CENTER, "c" to LiveWordLane.RIGHT), lanes(result))
            assertTrue(result.words.all { it.positioned })
            assertNull(result.rejection)
        }
    }

    /** A short word followed by a long pause must not drift to the centre as silent frames join its span. */
    @Test fun aPauseDoesNotPullAWordToTheCentre() {
        val r = room()
        val result = run(r.quiet(15) + r.speech(8, loud, soft) + r.quiet(30), listOf(10 to "a"))
        assertEquals(listOf("a" to LiveWordLane.LEFT), lanes(result))
    }

    /** Seen on the emulator: the next word is timed well after the next speaker began. */
    @Test fun theNextSpeakerDoesNotTakeThePreviousWord() {
        val r = room()
        val result = run(r.quiet(15) + r.speech(20, loud, soft) + r.quiet(5) + r.speech(40, soft, loud),
            listOf(10 to "a", 55 to "b"))
        assertEquals(listOf("a" to LiveWordLane.LEFT, "b" to LiveWordLane.RIGHT), lanes(result))
    }

    /** Seen on the emulator: the last word is timed after its sound ended. */
    @Test fun aWordTimedAfterItsSoundStaysWithThatSound() {
        val r = room()
        val result = run(r.quiet(15) + r.speech(20, soft, loud) + r.quiet(25), listOf(10 to "a", 36 to "b"))
        assertEquals(listOf("a" to LiveWordLane.RIGHT, "b" to LiveWordLane.RIGHT), lanes(result))
    }

    /** The first word can start inside the retained lead-in, before the voice detector fires. */
    @Test fun leadInFramesKeepTheirPosition() {
        val r = room()
        val result = run(r.quiet(15) + List(10) { r.frame(120.0, 480.0, 40.0) } + r.speech(20, loud, loud),
            listOf(0 to "a", 10 to "b"))
        assertEquals(listOf("a" to LiveWordLane.RIGHT, "b" to LiveWordLane.CENTER), lanes(result))
        assertTrue(result.words.all { it.positioned })
    }

    private fun assertNoPosition(result: Run) {
        assertFalse(result.words.isEmpty())
        assertTrue(result.words.all { !it.positioned && it.lane == LiveWordLane.CENTER })
    }

    @Test fun monoCaptureHasNoPosition() {
        assertNoPosition(run(threeSpeakers(room()), threeWords, stereo = false))
    }

    @Test fun duplicatedChannelsAreRejectedAndNeverPlaced() {
        val frames = threeSpeakers(room()).map { f -> f.copyOf().also { for (i in 0 until 320) it[2 * i + 1] = it[2 * i] } }
        val result = run(frames, threeWords)
        assertEquals(StereoCaptureContract.Failure.DUPLICATE_CHANNELS, result.rejection)
        assertNoPosition(result)
    }

    /** One signal copied to both channels at different levels is not two microphones. */
    @Test fun aScaledCopyOfOneChannelIsNeverPlaced() {
        val frames = threeSpeakers(room()).map { f -> f.copyOf().also { for (i in 0 until 320) it[2 * i + 1] = (it[2 * i] / 3).toShort() } }
        assertNoPosition(run(frames, threeWords))
    }

    @Test fun signalFiguresTellACopyFromTwoChannels() {
        fun figures(frames: List<ShortArray>) = StereoCaptureContract.SignalMeter()
            .also { meter -> frames.forEach { meter.observe(it, it.size) } }.result()!!
        val two = figures(room().speech(20, loud, soft))
        assertEquals(20 * 320, two.frames)
        assertTrue(two.identicalPermille < 10)
        assertTrue(two.firstRms > 2 * two.secondRms)
        val copy = figures(room().speech(20, loud, soft).map { f -> f.copyOf().also { for (i in 0 until 320) it[2 * i + 1] = it[2 * i] } })
        assertEquals(1000, copy.identicalPermille)
        assertEquals(1000.0, copy.correlationPermille!!.toDouble(), 1.0)
        assertNull(StereoCaptureContract.SignalMeter().result())
    }

    @Test fun aRouteThatAppearsLateIsStillVerifiedAndOneThatNeverDoesStaysRejected() {
        val missing = StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.ROUTED_DEVICE_NULL)
        val ready = StereoCaptureContract.Probe.Ready(route)
        fun wait(readyAt: Int): Pair<StereoCaptureContract.Probe, Int> {
            var probes = 0
            val result = StereoCaptureContract.awaitStartup({ true }, { if (++probes >= readyAt) ready else missing }, {},
                StereoCaptureContract.STARTUP_PROBES)
            return result to probes
        }
        assertEquals(ready to 30, wait(30))
        assertEquals(missing to StereoCaptureContract.STARTUP_PROBES, wait(Int.MAX_VALUE))
    }

    @Test fun mappingShapesKeepOnlyChannelNumbers() {
        val shapes = StereoCaptureContract.micShapes(listOf(StereoCaptureContract.Mic(5, "private-name",
            listOf(StereoCaptureContract.Channel(0, false), StereoCaptureContract.Channel(1, true)))))
        assertEquals(listOf(StereoCaptureContract.MicShape(listOf(1), listOf(0))), shapes)
        assertFalse(shapes.toString().contains("private-name"))
    }
}
