package kr.kivilab.appbot.ui

import kr.kivilab.appbot.McpSessionRecorder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Invented words only; no microphone, model or archive is opened. */
class DictationLiveReportTest {
    private var clock = 1_000L
    private val stats = DictationLiveStats { clock }
    private fun words(vararg w: Pair<String, LiveWordLane>) = LocalCaptionPreview.View("", w.joinToString(" ") { it.first },
        w.map { LiveWord(it.first, false, it.second) })

    private fun inputs(saved: List<DictationLiveReport.Sentence>? = listOf(DictationLiveReport.Sentence(900, "저장문장")),
        active: Boolean = true, mode: DictationStereoTrial.Mode? = DictationStereoTrial.Mode.VERIFIED_STEREO,
        model: DictationLiveReport.Model = DictationLiveReport.Model(null, 100, 100, true),
        backlog: DictationBacklogMonitor.Level = DictationBacklogMonitor.Level.KEEPING_UP,
        asrMode: DictationAsrPolicy.Mode = DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN) =
        DictationLiveReport.Inputs(model, true, active, mode, backlog, false, stats.snapshot(), saved, 7, clock, asrMode = asrMode)

    @Test fun snapshotCountsRevisionsAgeAndSentences() {
        stats.start()
        stats.observe(words("하나" to LiveWordLane.LEFT, "둘" to LiveWordLane.RIGHT))
        clock = 1_300
        stats.observe(words("하나" to LiveWordLane.LEFT, "둘" to LiveWordLane.RIGHT, "셋" to LiveWordLane.RIGHT))
        val held = stats.snapshot()
        clock = 1_500
        stats.observe(words("하나" to LiveWordLane.LEFT, "둘" to LiveWordLane.RIGHT, "셋" to LiveWordLane.RIGHT)) // unchanged
        assertSame(held, stats.snapshot())
        stats.submitted(archived = true, fromLive = false)
        stats.submitted(archived = false, fromLive = false)
        assertEquals(0L, held.finals) // a published snapshot never changes

        val out = DictationLiveReport.json(inputs()) { 1L }
        assertEquals("granted", out.getString("text_access"))
        assertEquals("ready", out.getJSONObject("live_model").getString("state"))
        assertEquals("stereo", out.getString("input_mode"))
        assertEquals(DictationStereoTrial.Mode.VERIFIED_STEREO.displayKorean(), out.getString("input_note"))
        assertFalse(out.getBoolean("input_loss"))
        val lines = out.getJSONArray("live_lines")
        val left = lines.getJSONObject(0)
        val right = lines.getJSONObject(1)
        assertEquals("left", left.getString("lane")); assertEquals("하나", left.getString("text"))
        assertEquals(1L, left.getLong("revision")); assertEquals(500L, left.getLong("age_ms"))
        assertEquals("둘 셋", right.getString("text")); assertEquals(3, right.getInt("chars"))
        assertEquals(2L, right.getLong("revision")); assertEquals(200L, right.getLong("age_ms"))
        assertTrue(left.isNull("speaker"))
        val sentence = out.getJSONArray("saved_sentences").getJSONObject(0)
        assertEquals("저장문장", sentence.getString("text")); assertEquals(900L, sentence.getLong("at_ms"))
        val counters = out.getJSONObject("counters")
        assertEquals(3L, counters.getLong("live_updates")); assertEquals(1L, counters.getLong("finals"))
        assertEquals(1L, counters.getLong("dropped_clips")); assertEquals(1_000L, counters.getLong("since_ms"))
        assertEquals(7L, out.getLong("version_code"))

        stats.stop()
        val stopped = DictationLiveReport.json(inputs(active = false)) { 1L }
        assertEquals(0, stopped.getJSONArray("live_lines").length())
        assertTrue(stopped.isNull("input_mode")); assertTrue(stopped.isNull("input_note"))
        assertEquals(1L, stopped.getJSONObject("counters").getLong("finals"))
    }

    @Test fun aLineNamesItsSpeakerNumberOnceTheVoiceIsKnown() {
        stats.start()
        stats.observe(words("하나" to LiveWordLane.CENTER), 4)
        fun line() = DictationLiveReport.json(inputs()) { 1L }.getJSONArray("live_lines").getJSONObject(0)
        assertTrue(line().isNull("speaker"))
        stats.observe(words("하나" to LiveWordLane.CENTER), 4) { if (it == 4L) 2 else null }
        assertEquals(2, line().getInt("speaker"))
        assertEquals(1L, line().getLong("revision")) // the words did not change
    }

    @Test fun switchOffOrRevokedCarriesNoRecognizedText() {
        stats.start()
        stats.observe(LocalCaptionPreview.View("비밀", "이야기"))
        var asked = 0
        val off = DictationLiveReport.json(inputs()) { null }
        asked = 0
        val revoked = DictationLiveReport.json(inputs()) { if (asked++ == 0) 1L else null }
        val regranted = DictationLiveReport.json(inputs()) { (asked++).toLong() }
        for (out in listOf(off, revoked, regranted)) {
            val all = out.toString()
            for (secret in listOf("비밀", "이야기", "저장문장")) assertFalse(all.contains(secret))
            assertEquals("owner_switch_off", out.getString("text_access"))
            val line = out.getJSONArray("live_lines").getJSONObject(0)
            assertTrue(line.isNull("text")); assertEquals(5, line.getInt("chars")); assertEquals(1L, line.getLong("revision"))
            val sentence = out.getJSONArray("saved_sentences").getJSONObject(0)
            assertTrue(sentence.isNull("text")); assertEquals(4, sentence.getInt("chars"))
        }
    }

    @Test fun unknownStaysNullAndTheModelStatesAreDistinct() {
        val idle = DictationLiveReport.json(inputs(saved = null, active = false, mode = null,
            model = DictationLiveReport.Model(null, 0, 200, false))) { null }
        for (key in listOf("input_mode", "input_note", "processing_status", "input_loss", "saved_sentences", "counters"))
            assertTrue(key, idle.isNull(key))
        assertEquals("absent", idle.getJSONObject("live_model").getString("state"))
        assertTrue(idle.getJSONObject("live_model").isNull("percent"))
        val loading = DictationLiveReport.json(inputs(model = DictationLiveReport.Model(50, 0, 200, false),
            mode = DictationStereoTrial.Mode.TRYING)) { null }
        assertEquals("downloading", loading.getJSONObject("live_model").getString("state"))
        assertEquals(25L, loading.getJSONObject("live_model").getLong("percent"))
        assertEquals(50L, loading.getJSONObject("live_model").getLong("bytes"))
        assertTrue(loading.isNull("input_mode"))
        stats.start()
        val lost = DictationLiveReport.json(inputs(mode = DictationStereoTrial.Mode.FALLBACK_MAPPING,
            backlog = DictationBacklogMonitor.Level.LOST)) { null }
        assertEquals("mono", lost.getString("input_mode"))
        assertTrue(lost.getBoolean("input_loss"))
        assertEquals("처리 상태: 일부 입력 누락", lost.getString("processing_status"))
    }

    @Test fun streamingRecognizerIsCountedAndIdleHasAReason() {
        var calls = 0
        var engine: StreamingAsr? = null
        val asr = object : StreamingAsr {
            override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> {
                if (++calls == 3) error("native failure")
                return listOf(StreamingAsr.Token(0f, " 낱말"))
            }
            override fun reset() {}
        }
        val stream = CountedLiveWordStream(StreamingLiveWords { engine }, stats)
        fun read(active: Boolean = true, loaded: Boolean = true, ready: Boolean = true) = DictationLiveReport.json(
            inputs(active = active, model = DictationLiveReport.Model(null, 0, 200, ready)).copy(engineLoaded = loaded)) { null }
            .getJSONObject("live_stream")
        assertTrue(read(active = false).isNull("streams_begun"))
        stats.start()
        assertFalse(stream.begin()) // no engine: nothing begun
        assertEquals("model_absent", read(loaded = false, ready = false).getString("idle_reason"))
        assertEquals("engine_not_loaded", read(loaded = false).getString("idle_reason"))
        assertEquals("waiting_for_speech", read().getString("idle_reason"))
        assertEquals("dictation_off", read(active = false).getString("idle_reason"))
        engine = asr
        assertTrue(stream.begin())
        val pcm = ShortArray(320)
        assertNotNull(stream.frame(pcm, 0, 320, null))
        assertNull(stream.frame(pcm, 0, 320, null)) // same words
        assertEquals("streaming", read().getString("state"))
        assertTrue(read().isNull("idle_reason"))
        assertNull(stream.frame(pcm, 0, 320, null)) // fails
        assertNull(stream.frame(pcm, 0, 320, null)) // counted once
        assertTrue(stream.failed)
        val after = read()
        assertEquals("last_stream_failed", after.getString("idle_reason"))
        assertEquals(1L, after.getLong("streams_begun"))
        assertEquals(1L, after.getLong("word_updates"))
        assertEquals(1L, after.getLong("failures"))
        stream.reset()
        assertEquals("idle", read().getString("state"))
    }

    @Test fun theTailFlushReachesTheRecognizerThroughTheCounter() {
        var fail = false
        val asr = object : StreamingAsr {
            override fun feed(pcm: ShortArray, offset: Int, count: Int) = listOf(StreamingAsr.Token(0f, " 앞"))
            override fun finish(): List<StreamingAsr.Token> {
                if (fail) error("native failure")
                return listOf(StreamingAsr.Token(0f, " 앞"), StreamingAsr.Token(0.1f, " 끝"))
            }
            override fun reset() {}
        }
        val stream = CountedLiveWordStream(StreamingLiveWords { asr }, stats)
        stats.start()
        stream.begin()
        stream.frame(ShortArray(320), 0, 320, null)
        assertEquals("앞 끝", stream.finish()?.text)
        assertEquals(2L, stats.snapshot().wordUpdates)
        stream.reset()
        stream.begin()
        stream.frame(ShortArray(320), 0, 320, null)
        fail = true
        assertNull(stream.finish())
        assertEquals(1L, stats.snapshot().streamFailures)
    }

    @Test fun toolArgumentsAndTheCliShapeStayNarrow() {
        assertEquals(5, DictationLiveReport.limit(JSONObject()))
        assertEquals(20, DictationLiveReport.limit(JSONObject().put("limit", 500)))
        assertEquals(0, DictationLiveReport.limit(JSONObject().put("limit", -1)))
        assertNull(DictationLiveReport.limit(JSONObject().put("limit", "5")))
        assertNull(DictationLiveReport.limit(JSONObject().put("start", true)))
        val detail = { JSONObject().put("live_lines", JSONArray()) }
        fun status(route: DictationStatus.Route) = DictationStatus.result(route, false, DictationForegroundGate.Phase.OFF,
            { "unsupported" }, { WhisperReviewStore.Mode.OFF }, { null }, detail = detail)
        assertTrue(status(DictationStatus.Route.ALL).has("live_lines"))
        assertFalse(status(DictationStatus.Route.MODEL).has("live_lines"))
    }

    @Test fun transcriptNeverKeepsTheAnswer() {
        val answer = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "비밀")))
        val cli = JSONObject().put("args", JSONArray(listOf("dictation", "status")))
        for ((name, args) in listOf("dictation_status" to JSONObject(), "wkappbot_cli" to cli,
            "wkappbot_cli" to JSONObject().put("args", "dictation status")))
            assertFalse(McpSessionRecorder.dictationRedacted(name, args, answer).toString().contains("비밀"))
        assertSame(answer, McpSessionRecorder.dictationRedacted("a11y_tree", JSONObject(), answer))
    }
}
