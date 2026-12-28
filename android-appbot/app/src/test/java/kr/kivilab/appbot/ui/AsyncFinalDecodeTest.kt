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
    private class Fixture(bound: Int = DictationFinalQueue.BOUND_SAMPLES, private val words: Boolean = true,
        write: OfflineDictationResults.Write = OfflineDictationResults.Write.INSERTED,
        private val heard: (Short) -> String = { "final$it" }) : AutoCloseable {
        val stats = DictationLiveStats().also { it.start() }
        val rows = mutableListOf<Pair<Long, String>>()
        val links = mutableListOf<Pair<Long, Long?>>()
        val results = OfflineDictationResults({ _, sequence, _, text, _ ->
            rows.add(sequence to text); write
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        /** The first decode stands for a 10 s final: it finishes only when the test releases it. */
        val release = CountDownLatch(1)
        val decodes = AtomicInteger()
        val pcm = ConcurrentLinkedQueue<ShortArray>()
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                pcm.add(audio)
                val value = audio.take(count).first { it.toInt() != 0 }
                if (decodes.incrementAndGet() == 1) check(release.await(30, TimeUnit.SECONDS))
                OfflineDictationPipeline.Observation.Endpoint(heard(value), OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
            }, null, liveStream = if (words) Live() else null, deferFinals = true,
                onProgress = { presentation.progress(route(), it) }),
            asynchronousCapture = true, asyncFinals = true, onFinalWaiting = presentation::hold,
            onFinalDone = presentation::release, finalBoundSamples = bound, onSubmitted = stats::submitted,
            onSaved = { key, saved -> links.add(saved.sequence to presentation.ordinalOf(key)) })
        private fun route(): OfflineDictationResults.Route? = graph.routeForPresentation()
        /** Advances as the owner's loop does, then returns the on-screen live rows' text. */
        fun screen(): List<String> {
            graph.advance()
            presentation.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
            return (presentation.held().map { it.second } + listOfNotNull(presentation.current()?.row()))
                .map { it.view.stable + it.view.tentative }
        }
        fun screenUntil(done: (List<String>) -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!done(screen())) { check(System.nanoTime() < deadline); Thread.sleep(1) }
        }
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

    @Test fun everySavedSentenceNamesTheUtteranceItCameFrom() {
        for (words in listOf(true, false)) Fixture(words = words).use { f ->
            f.release.countDown()
            for (i in 1..3) f.sentence(i * 100)
            f.screenUntil { f.links.size == 3 }
            assertEquals(f.rows.map { it.first }, f.links.map { it.first })
            assertEquals(listOf<Long?>(1, 2, 3), f.links.map { it.second }) // also without live words
        }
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

    @Test fun endedSentenceStaysOnScreenDuringATenSecondFinalAndBecomesOneArchiveEntry() = Fixture().use { f ->
        repeat(10) { f.source.frames.add(100) }
        f.screenUntil { it == listOf("live100") }
        repeat(32) { f.source.frames.add(0) }
        f.screenUntil { f.presentation.held().size == 1 }
        repeat(10) { f.source.frames.add(200) }
        f.screenUntil { it == listOf("live100", "live200") }
        val rows = f.presentation.held().map { it.second } + listOfNotNull(f.presentation.current()?.row())
        assertEquals(2, DictationLiveRows.project(rows).map { it.key }.distinct().size)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10) // the fake final takes this long
        while (System.nanoTime() < end) {
            assertEquals(listOf("live100", "live200"), f.screen())
            assertTrue(f.rows.isEmpty())
            Thread.sleep(50)
        }
        f.release.countDown()
        f.screenUntil { it == listOf("live200") }
        assertEquals(listOf("final100"), f.rows.map { it.second })
    }

    @Test fun withoutLiveWordsNoRowIsShownWhileItWaits() = Fixture(words = false).use { f ->
        f.sentence(100)
        f.advanceUntil { f.decodes.get() == 1 }
        repeat(20) { assertEquals(emptyList<String>(), f.screen()) }
        f.release.countDown()
        f.screenUntil { it.isEmpty() }
        f.advanceUntil { f.rows.size == 1 } // without live words the screen is empty before the final too
        assertEquals(listOf("final100"), f.rows.map { it.second })
    }

    @Test fun revocationClearsWaitingRows() = Fixture().use { f ->
        f.sentence(100)
        f.screenUntil { it.size == 1 }
        f.presentation.stop()
        assertTrue(f.presentation.held().isEmpty())
    }

    @Test fun atTheAudioBoundTheOldestSentenceIsArchivedFromLiveWordsWithoutStoppingFrames() =
        Fixture(bound = 12_000).use { f -> // each sentence keeps 4,800 samples: the third one passes the bound
            for (i in 1..3) f.sentence(i * 100)
            f.advanceUntil { f.rows.size == 2 } // while the first decode is still held
            assertEquals(listOf("live100", "live200"), f.rows.map { it.second })
            assertEquals(1L, f.release.count)
            f.release.countDown()
            f.advanceUntil { f.rows.size == 3 } // let the abandoned borrow return before adding more audio
            f.sentence(400)
            f.advanceUntil { f.rows.size == 4 }
            assertEquals(listOf("live100", "live200", "final300", "final400"), f.rows.map { it.second })
            assertTrue(f.rows.map { it.first }.zipWithNext().all { it.first < it.second })
            assertTrue(f.pcm.all { audio -> audio.all { it.toInt() == 0 } })
        }

    @Test fun atTheBoundASentenceWithoutLiveWordsIsWaitedForNotDropped() =
        Fixture(bound = 12_000, words = false).use { f ->
            for (i in 1..5) f.sentence(i * 100)
            Thread { Thread.sleep(300); f.release.countDown() }.start()
            f.advanceUntil { f.rows.size == 5 }
            assertEquals((1..5).map { "final${it * 100}" }, f.rows.map { it.second })
        }

    @Test fun statusCountsEverySentenceWhereItIsSubmittedEvenSeveralInOneAdvance() =
        Fixture(bound = 14_400).use { f ->
            for (i in 1..4) f.sentence(i * 100)
            f.advanceUntil { f.rows.size == 2 }
            repeat(200) { f.graph.advance() }
            f.release.countDown()
            Thread.sleep(500) // both waiting decodes finish before the worker looks again
            f.graph.advance()
            val counted = f.stats.snapshot()
            assertEquals(4, f.rows.size)
            assertEquals(2L, counted.finals)
            assertEquals(2L, counted.finalsFromLive)
            assertEquals(0L, counted.droppedClips)
        }

    @Test fun wordsShownLiveAreSavedWhenTheFinalHeardNone() {
        for (words in listOf(true, false)) Fixture(words = words,
            heard = { if (it.toInt() == 100) "(음악)" else if (it.toInt() == 200) " " else "final$it" }).use { f ->
            f.release.countDown()
            for (i in 1..3) f.sentence(i * 100)
            f.advanceUntil { f.stats.snapshot().let { it.finals + it.finalsFromLive + it.droppedClips } == 3L }
            assertEquals(if (words) listOf("live100", "live200", "final300") else listOf("final300"), f.rows.map { it.second })
            assertEquals(if (words) 0L else 2L, f.stats.snapshot().droppedClips)
        }
    }

    @Test fun aRefusedWriteIsADroppedClip() = Fixture(write = OfflineDictationResults.Write.ALREADY_EXISTS).use { f ->
        f.sentence(100)
        f.advanceUntil { f.decodes.get() == 1 }
        f.release.countDown()
        f.advanceUntil { f.stats.snapshot().droppedClips == 1L }
        assertEquals(0L, f.stats.snapshot().finals)
    }

    @Test fun aSentenceAwaitingItsFinalIsListedAsCorrectingUnderTheSameGrant() = Fixture().use { f ->
        repeat(10) { f.source.frames.add(100) }
        f.screenUntil { it == listOf("live100") }
        f.stats.observe(f.presentation, true)
        repeat(32) { f.source.frames.add(0) }
        f.screenUntil { f.presentation.held().size == 1 }
        repeat(10) { f.source.frames.add(200) }
        f.screenUntil { it == listOf("live100", "live200") }
        f.stats.observe(f.presentation, true)
        fun lines(grant: Long?) = DictationLiveReport.json(DictationLiveReport.Inputs(
            DictationLiveReport.Model(null, 1, 1, true), true, true, null, DictationBacklogMonitor.Level.KEEPING_UP, false,
            f.stats.snapshot(), emptyList(), 1, System.currentTimeMillis())) { grant }.getJSONArray("live_lines")
        val on = lines(1L)
        assertEquals(listOf("correcting" to "live100", "live" to "live200"),
            (0 until on.length()).map { on.getJSONObject(it).getString("state") to on.getJSONObject(it).getString("text") })
        assertEquals(1L, on.getJSONObject(0).getLong("revision")) // same words as before it started waiting
        val off = lines(null)
        assertEquals("correcting", off.getJSONObject(0).getString("state"))
        assertTrue(off.getJSONObject(0).isNull("text"))
        assertEquals(7, off.getJSONObject(0).getInt("chars"))
        f.stats.observe(f.presentation, false)
        assertEquals(0, lines(1L).length())
    }

    @Test fun everyLiveWordStaysInOrderWithItsUtteranceAndStartTime() {
        val results = OfflineDictationResults({ _, _, _, _, _ -> OfflineDictationResults.Write.INSERTED })
        val route = checkNotNull(results.openRoute(checkNotNull(results.startAuthorizedSession())))
        val key = checkNotNull(results.beginUtterance(route))
        val tokens = (0 until 900).map { StreamingAsr.Token(it / 50f, " w$it") }
        val words = checkNotNull(LiveWordDeltaReducer().update(tokens, 900) { _, _ -> emptyList() })
        val text = words.joinToString(" ") { it.text }
        assertTrue(text.length > 1600)
        assertTrue(results.partial(key, 0, text, audioBacked = true, words = words))
        val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
        presentation.progress(route, DictationLiveProgress.collecting(1))
        presentation.advanced(route, route to checkNotNull(results.currentPreview(route)))
        val shown = checkNotNull(checkNotNull(presentation.current()).row())
        assertEquals(tokens.map { it.text.trim() }, shown.view.words.map { it.text })
        assertEquals(tokens.map { it.startSeconds }, shown.view.words.map { it.startSeconds })
        assertEquals(setOf(shown.utteranceOrdinal), shown.view.words.map { it.utterance as Long? }.toSet())
        presentation.progress(route, null)
        presentation.hold(key, route, results.currentPreview(route))
        val held = presentation.held().single().second
        assertEquals(shown.utteranceOrdinal, held.utteranceOrdinal)
        assertEquals(tokens.map { it.text.trim() }, held.view.words.map { it.text })
        assertTrue(held.view.words.all { it.utterance == held.utteranceOrdinal })
    }

    @Test fun flushingTheLiveStreamLeavesTheAudioHandedToTheFinalDecodeUnchanged() {
        fun decodedAudio(tail: Boolean): List<Short> {
            var heard = emptyList<Short>()
            var flushed = 0
            val live = object : LiveWordStream {
                override fun begin() = true
                override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?) = null
                override fun finish(): OfflineDictationPipeline.Observation.Partial? {
                    flushed++
                    return if (tail) OfflineDictationPipeline.Observation.Partial("tail") else null
                }
                override val failed = false
                override fun reset() {}
            }
            val utterance = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { audio, count ->
                heard = audio.take(count)
                OfflineDictationPipeline.Observation.Discard
            }, null, liveStream = live)
            repeat(10) { utterance.acceptPcm16(ShortArray(320) { 100 }, 320) }
            repeat(32) { utterance.acceptPcm16(ShortArray(320), 320) }
            assertEquals(1, flushed)
            return heard
        }
        val without = decodedAudio(false)
        assertTrue(without.isNotEmpty())
        assertEquals(without, decodedAudio(true))
    }
}
