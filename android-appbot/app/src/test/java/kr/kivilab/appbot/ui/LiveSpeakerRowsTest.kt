package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/** Invented words and vectors only; no microphone, model or recording. */
class LiveSpeakerRowsTest {
    private val a = floatArrayOf(1f, 0f, 0f)
    private val b = floatArrayOf(0f, 1f, 0f)

    private fun row(utterance: Long, vararg words: String, progress: DictationLiveProgress? = null, stable: Boolean = false) =
        DictationLiveRows.Row(null, LocalCaptionPreview.View("", words.joinToString(" "),
            words.mapIndexed { i, it -> LiveWord(it, stable, if (i % 2 == 0) LiveWordLane.LEFT else LiveWordLane.RIGHT, utterance) }),
            progress, DictationLiveRows.SourceState.ACTIVE, utteranceOrdinal = utterance)
    private fun texts(rows: List<DictationLiveRows.Row>) = rows.map { it.speakerLabel to it.view.stable + it.view.tentative }

    @Test fun eachSpeakerHasOneLineWithAllOfTheirWords() {
        val speakers = mapOf(1L to 1, 2L to 2, 3L to 1, 4L to 2)
        val rows = LiveSpeakerRows.merge(listOf(row(1, "가", "나"), row(2, "다"), row(3, "라", "마"), row(4, "바")), speakers::get)
        assertEquals(listOf("화자 1" to "가 나 라 마", "화자 2" to "다 바"), texts(rows))
        assertTrue("one line, not one per input channel", rows.all { r -> r.view.words.all { it.lane == LiveWordLane.CENTER } })
        // the screen shows exactly these lines, by that name, without inventing another speaker
        val shown = DictationLiveRows.UnknownAliases().project(DictationLiveRows.Snapshot(rows, null, captureActive = true))
        assertEquals(listOf("화자 1 : ", "화자 2 : "), shown.map { DictationChatPresentation.live(it).prefix })
    }

    @Test fun aThousandWordsStayOnTheLine() {
        val rows = LiveSpeakerRows.merge((1L..100L).map { u -> row(u, *Array(10) { "w$u-$it" }) }) { 1 }
        assertEquals(1, rows.size)
        assertEquals(1000, rows[0].view.words.size)
        assertEquals("w100-9", rows[0].view.words.last().text)
    }

    @Test fun anUnknownVoiceWaitsOnTheLastLineThenItsWordsMoveWithoutACopy() {
        val spoken = listOf(row(1, "먼저"), row(2, "나중"))
        assertEquals(listOf("화자 2" to "나중", "화자 확인 중" to "먼저"), texts(LiveSpeakerRows.merge(spoken) { if (it == 2L) 2 else null }))
        val known = LiveSpeakerRows.merge(spoken) { if (it == 2L) 2 else 1 }
        assertEquals(listOf("화자 1" to "먼저", "화자 2" to "나중"), texts(known))
        assertEquals(listOf("live:source:speaker-1", "live:source:speaker-2"), known.map { it.key })
    }

    @Test fun onlyTheSpeakingLineEndsWithTheSoundCode() {
        val waiting = DictationLiveRows.Row(null, LocalCaptionPreview.View("", "끝 ${SingleRouteLivePresentation.CORRECTING}",
            listOf(LiveWord("끝", false, utterance = 1), LiveWord(SingleRouteLivePresentation.CORRECTING, false, utterance = 1))),
            null, DictationLiveRows.SourceState.ACTIVE, utteranceOrdinal = 1)
        val sound = DictationLiveProgress.collecting(5, "\u2581\u2582")
        // speaker 1 talks again before the first sentence was saved, with no word yet
        val again = LiveSpeakerRows.merge(listOf(waiting, row(2, "옆"), row(3, progress = sound))) { if (it == 2L) 2 else 1 }
        assertNotNull(DictationChatPresentation.liveTail(again[0], null))
        assertNull(DictationChatPresentation.liveTail(again[1], null))
        assertEquals("끝 ${SingleRouteLivePresentation.CORRECTING}", texts(again)[0].second)
        val done = LiveSpeakerRows.merge(listOf(waiting)) { 1 }
        assertNull(DictationChatPresentation.liveTail(done[0], sound))
    }

    @Test fun whisperTextWithoutWordsIsKeptAndTheStablePartIsAPrefix() {
        val text = DictationLiveRows.Row(null, LocalCaptionPreview.View("첫 ", "문장"), null,
            DictationLiveRows.SourceState.ACTIVE, utteranceOrdinal = 2)
        val rows = LiveSpeakerRows.merge(listOf(row(1, "가", "나", stable = true), text)) { 1 }
        assertEquals("가 나", rows[0].view.stable)
        assertEquals(" 첫 문장", rows[0].view.tentative)
        assertEquals(emptyList<DictationLiveRows.Row>(), LiveSpeakerRows.merge(emptyList()) { 1 })
    }

    @Test fun voicesAreNumberedInOrderAndALookAheadLearnsNothing() {
        val turns = LiveSpeakerTurns(.5f, maxSpeakers = 2)
        assertEquals(1, turns.peek(a))
        assertEquals(1, turns.peek(b)) // still nobody known
        assertEquals(1, turns.assign(a))
        assertEquals(2, turns.peek(b))
        assertEquals(2, turns.assign(b))
        assertEquals(1, turns.assign(floatArrayOf(.9f, .1f, 0f)))
        assertNull("the table is full", turns.assign(floatArrayOf(0f, 0f, 1f)))
        turns.reset()
        assertEquals(1, turns.assign(b))
    }

    @Test fun aLoudTurnWeighsNoMoreAndBadVectorsAreIgnored() {
        val turns = LiveSpeakerTurns(.7f)
        turns.assign(floatArrayOf(1f, 0f))
        assertEquals(1, turns.assign(floatArrayOf(100f, 100f)))
        assertEquals(2, turns.assign(floatArrayOf(0f, 1f))) // 67.5 degrees from the fair average
        for (bad in listOf(floatArrayOf(), floatArrayOf(0f, 0f), floatArrayOf(Float.NaN, 1f))) assertNull(turns.assign(bad))
    }

    /** Runs when told to, on this thread. */
    private class Later : AbstractExecutorService() {
        val tasks = ArrayDeque<Runnable>()
        private var down = false
        fun run() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
        override fun execute(command: Runnable) { if (down) throw java.util.concurrent.RejectedExecutionException() else tasks.add(command) }
        override fun shutdown() { down = true }
        override fun shutdownNow(): MutableList<Runnable> { down = true; return mutableListOf() }
        override fun isShutdown() = down
        override fun isTerminated() = down && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    @Test fun aNumberAppearsWhileSpokenIsCorrectedAtTheEndAndTheSpeechIsWiped() {
        val worker = Later()
        val voices = ArrayDeque(listOf(a, b, floatArrayOf(.95f, .05f, 0f)))
        val speakers = LiveUtteranceSpeakers(.5f, .5f, worker) { voices.removeFirst().copyOf() }
        val pcm = ShortArray(4) { 7 }
        speakers.voice(1, pcm, ended = true); worker.run()
        assertEquals(1, speakers.of(1))
        assertTrue(pcm.all { it == 0.toShort() })
        speakers.voice(2, ShortArray(4), ended = false); worker.run()
        assertEquals(2, speakers.of(2))
        speakers.voice(2, ShortArray(4), ended = true); worker.run()
        assertEquals(1, speakers.of(2))
        assertNull(speakers.of(3))
    }

    @Test fun lookAheadsAreDroppedWhileBusyAndStopForgetsEverything() {
        val worker = Later()
        var measured = 0
        val speakers = LiveUtteranceSpeakers(.5f, .5f, worker) { measured++; a.copyOf() }
        speakers.voice(1, ShortArray(4), ended = true)
        val late = ShortArray(4) { 7 }
        speakers.voice(2, late, ended = false)
        assertTrue(late.all { it == 0.toShort() })
        val queued = ShortArray(4) { 7 }
        speakers.voice(3, queued, ended = true)
        worker.tasks.removeFirst().run()
        assertEquals(1, speakers.of(1))
        speakers.close(); speakers.close()
        worker.run()
        assertEquals("nothing is measured after stop", 1, measured)
        assertTrue(queued.all { it == 0.toShort() })
        assertNull(speakers.of(1))
        val after = ShortArray(4) { 7 }
        speakers.voice(4, after, ended = true)
        assertTrue(after.all { it == 0.toShort() })
    }

    @Test fun aFailedMeasureLeavesTheWordsOnTheWaitingLine() {
        val worker = Later()
        val speakers = LiveUtteranceSpeakers(.5f, .5f, worker) { error("native failure") }
        speakers.voice(1, ShortArray(4), ended = true); worker.run()
        assertNull(speakers.of(1))
    }

    /** The recognizer offers the speech so far at 1.5 s and 3 s of speech, and once more at the end; never for a short turn. */
    @Test fun theUtteranceOffersItsVoiceWhileSpokenAndAtTheEnd() {
        fun offered(voicedFrames: Int): List<Pair<Int, Boolean>> {
            val out = ArrayList<Pair<Int, Boolean>>()
            val detector = object : BoundedOfflineUtterance.Detector {
                var heard = 0
                override fun speech(frame: ShortArray) = heard++ < voicedFrames
                override fun reset() {}
            }
            val recognizer = BoundedOfflineUtterance(detector, { _, _ -> OfflineDictationPipeline.Observation.Discard }, null,
                deferFinals = true, onVoice = { pcm, ended -> out.add(pcm.size / 320 to ended) })
            repeat(voicedFrames + 40) { recognizer.acceptPcm16(ShortArray(320) { 900 }, 320) }
            return out
        }
        assertEquals(emptyList<Pair<Int, Boolean>>(), offered(74))
        assertEquals(listOf(75 to false, 105 to true), offered(100))
        assertEquals(listOf(75 to false, 150 to false, 205 to true), offered(200))
    }
}
