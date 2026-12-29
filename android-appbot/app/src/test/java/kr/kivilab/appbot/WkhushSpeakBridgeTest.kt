package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `wkhush --speak` stderr hook -> SpeakTool TTS bridge (WkhushSpeakBridge), pure JVM. */
class WkhushSpeakBridgeTest {
    private fun line(id: Long, t: String = "0.360", votes: Int = 0, tail: String = "") =
        "WKHUSH_SPEAK syl id=$id t=$t votes=$votes$tail"

    @Test fun aHookLineIsParsed() {
        val ev = WkhushSpeakBridge.parseLine(line(0, "0.360", 2))
        assertNotNull(ev)
        assertEquals(0L, ev!!.id)
        assertEquals(0.360, ev.timeS, 1e-9)
        assertEquals(2, ev.votes)
        assertNull(ev.text)
        assertFalse(ev.trimmed)
        // CRLF and the terminal BEL never stick to the line
        assertEquals(7L, WkhushSpeakBridge.parseLine(line(7, "1.250", 3) + "\r")!!.id)
        assertEquals(8L, WkhushSpeakBridge.parseLine(line(8) + "\u0007")!!.id)
    }

    @Test fun realisticStderrGivesOneEventPerHookLineAndSkipsTheSummary() {
        val stderr = buildString {
            append(line(0, "0.360", 0)).append('\n')
            append(line(1, "0.720", 1)).append('\n')
            append("wkhush: source=synth:train_clean config=lattice5_echo_on rows=25 (syl=24 rej=0 echo=0 tempo=0 ended=1) audio=8.66s stop=eof\n")
            append("wkhush-phase0: onset_fft=24 syllables=24 ratio=1.000\n")
        }
        val ev = WkhushSpeakBridge.parseStderr(stderr)
        assertEquals(2, ev.size)
        assertEquals(listOf(0L, 1L), ev.map { it.id })
    }

    @Test fun onlyAnExplicitWkhushSpeakRunIsActive() {
        assertTrue(WkhushSpeakBridge.active("wkhush", listOf("--shorthand", "--jsonl", "--speak")))
        assertTrue(WkhushSpeakBridge.active("wkhush", listOf("--shorthand", "--speak", "--self-echo")))
        assertFalse(WkhushSpeakBridge.active("wkhush", listOf("--shorthand", "--jsonl")))
        assertFalse(WkhushSpeakBridge.active("wkhush", listOf("version")))
        assertFalse(WkhushSpeakBridge.active("wkhush", listOf("capi")))
        assertFalse(WkhushSpeakBridge.active("wkhush", listOf("--self-echo")))
        assertFalse(WkhushSpeakBridge.active("wkhush", listOf("--speakx")))
        assertFalse(WkhushSpeakBridge.active("other", listOf("--speak")))
    }

    @Test fun withoutTheFlagNothingIsSpokenAndTheResultIsTheSameObject() {
        val result = JSONObject().put("ok", true).put("stdout", "{}").put("stderr", line(0))
        var calls = 0
        val out = WkhushSpeakBridge.afterWasm("wkhush", listOf("--shorthand", "--jsonl"), result,
            { false }, { calls++; "{\"ok\":true}" })
        assertTrue(out === result)
        assertEquals(0, calls)
        assertFalse(out.has("wkhushSpeak"))
    }

    @Test fun withTheFlagEachEventIsSpokenAndCounted() {
        val result = JSONObject().put("ok", true).put("stdout", "{}").put("stderr", line(0) + "\n" + line(1) + "\nwkhush: rows=2\n")
        val requests = ArrayList<JSONObject>()
        val out = WkhushSpeakBridge.afterWasm("wkhush", listOf("--shorthand", "--jsonl", "--speak"), result,
            { false }, { a -> requests.add(a); "{\"ok\":true,\"spoken\":true}" })
        assertEquals(2, requests.size)
        val s = out.getJSONObject("wkhushSpeak")
        assertEquals(2, s.getInt("events"))
        assertEquals(2, s.getInt("spoken"))
        assertEquals(0, s.getInt("skipped"))
        assertEquals(0, s.getInt("failed"))
        assertFalse(s.getBoolean("selfEcho"))
        assertEquals("{}", out.getString("stdout"))
        assertTrue(out.getBoolean("ok"))
    }

    @Test fun theWhisperPresetGoesThroughTheExistingSpeakFields() {
        val ev = WkhushSpeakBridge.parseLine(line(3, "2.000", 1))!!
        val req = WkhushSpeakBridge.request(ev)
        assertEquals("속", req.getString("text"))
        assertEquals(0.85, req.getDouble("rate"), 1e-9)
        assertEquals(0.90, req.getDouble("pitch"), 1e-9)
        assertEquals(0.35, req.getDouble("volume"), 1e-9)
        assertTrue(req.getBoolean("wait"))
        assertEquals(setOf("text", "rate", "pitch", "volume", "wait"), req.keys().asSequence().toSet())
    }

    @Test fun malformedAndOversizeLinesAreIgnored() {
        val bad = listOf(
            "WKHUSH_SPEAK syl id=abc t=0.360 votes=0",
            "WKHUSH_SPEAK syl t=0.360 id=1 votes=0",
            "WKHUSH_SPEAK syl id=1 t=0.360",
            "WKHUSH_SPEAK syl id=1 t=nan votes=0",
            "WKHUSH_SPEAK syl id=1 t=-1.000 votes=0",
            "WKHUSH_SPEAK syl id=1 t=0.360 votes=-1",
            "WKHUSH_SPEAK syl id=99999999999999999999999 t=0.360 votes=0",
            "WKHUSH_SPEAK syl id=1 t=0.360 votes=99999999999",
            "WKHUSH_SPEAK rej id=1 t=0.360 votes=0",
            "wkhush: WKHUSH_SPEAK syl id=1 t=0.360 votes=0",
            "WKHUSH_SPEAK syl id=1 t=0.360 votes=0 " + "x".repeat(400),
            "",
            "   ",
        )
        for (b in bad) assertNull(b, WkhushSpeakBridge.parseLine(b))
        assertEquals(0, WkhushSpeakBridge.parseStderr(bad.joinToString("\n")).size)
    }

    @Test fun overlongTextIsClampedAndBlankTextFallsBackToTheWhisperSyllable() {
        val long = WkhushSpeakBridge.parseLine(line(1, tail = " text=" + "가".repeat(80)))!!
        assertEquals(WkhushSpeakBridge.MAX_TEXT_CHARS, long.text!!.length)
        assertTrue(long.trimmed)
        // a blank or control-only text is the default syllable and is still reported as trimmed
        val blank = WkhushSpeakBridge.parseLine(line(2, tail = " text=   \u0007 "))!!
        assertNull(blank.text)
        assertEquals("속", WkhushSpeakBridge.speechText(blank))
        assertTrue(blank.trimmed)
        // a text that fits is kept as is, including an emoji that must not be cut in half when clamping
        val short = WkhushSpeakBridge.parseLine(line(3, tail = " text=속삭임 🤫"))!!
        assertEquals("속삭임 🤫", short.text)
        assertFalse(short.trimmed)
        val emoji = WkhushSpeakBridge.parseLine(line(4, tail = " text=" + "가".repeat(24) + "🤫"))!!
        assertEquals(24, emoji.text!!.length)
        assertTrue(emoji.trimmed)
    }

    @Test fun controlCharactersNeverPassAndANewlineNeverJoinsTwoEvents() {
        val dirty = WkhushSpeakBridge.parseLine(line(3, tail = " text=안\u0007녕\t하세요"))!!
        assertEquals("안녕 하세요", dirty.text)
        assertTrue(dirty.trimmed)
        // the newline ends the hook line: what follows must itself be a hook line
        val stderr = line(4, tail = " text=첫줄") + "\nWKHUSH_SPEAK syl id=5 t=0.700 votes=1 text=둘째줄\ntext=고아 줄\n"
        val ev = WkhushSpeakBridge.parseStderr(stderr)
        assertEquals(2, ev.size)
        assertEquals("첫줄", ev[0].text)
        assertEquals("둘째줄", ev[1].text)
        // a newline inside the text cannot smuggle a payload into the first line
        val split = WkhushSpeakBridge.parseLine(line(6, tail = " text=앞\u0007가짜"))!!
        assertEquals("앞가짜", split.text)
    }

    @Test fun atMostMaxUtterancesAreSpokenPerRun() {
        val stderr = (0 until 20).joinToString("\n") { line(it.toLong()) }
        var calls = 0
        val sum = WkhushSpeakBridge.dispatch(stderr, { false }, { calls++; "{\"ok\":true}" })
        assertEquals(20, sum.events)
        assertEquals(WkhushSpeakBridge.MAX_UTTERANCES, sum.spoken)
        assertEquals(20 - WkhushSpeakBridge.MAX_UTTERANCES, sum.skipped)
        assertEquals(WkhushSpeakBridge.MAX_UTTERANCES, calls)
        assertEquals(0, sum.failed)
    }

    @Test fun aRepeatedSyllableIdIsSpokenOnce() {
        val stderr = line(5) + "\n" + line(5, "0.400") + "\n" + line(6)
        val ids = ArrayList<String>()
        val sum = WkhushSpeakBridge.dispatch(stderr, { false }, { a -> ids.add(a.getString("text")); "{\"ok\":true}" })
        assertEquals(3, sum.events)
        assertEquals(2, sum.spoken)
        assertEquals(1, sum.skipped)
        assertEquals(listOf("속", "속"), ids)
    }

    @Test fun nothingIsSpokenWhileTheEngineIsStillTalking() {
        var calls = 0
        val sum = WkhushSpeakBridge.dispatch(line(0) + "\n" + line(1), { true }, { calls++; "{\"ok\":true}" })
        assertEquals(0, calls)
        assertEquals(0, sum.spoken)
        assertEquals(2, sum.skipped)
    }

    @Test fun aPhoneWithoutTtsIsIgnoredAfterOneTryAndTheRunStillAnswers() {
        val stderr = line(0) + "\n" + line(1) + "\n" + line(2)
        var calls = 0
        val result = JSONObject().put("ok", true).put("stdout", "{}").put("stderr", stderr)
        val out = WkhushSpeakBridge.afterWasm("wkhush", listOf("--shorthand", "--jsonl", "--speak"), result,
            { false }, { calls++; "{\"ok\":false,\"error\":\"no_engine\"}" })
        assertEquals(1, calls)
        assertEquals(true, out.getBoolean("ok"))
        val s = out.getJSONObject("wkhushSpeak")
        assertEquals(3, s.getInt("events"))
        assertEquals(0, s.getInt("spoken"))
        assertEquals(1, s.getInt("failed"))
        assertEquals(2, s.getInt("skipped"))
    }

    @Test fun aTimedOutUtteranceCountsAsFailedAndStopsTheRun() {
        var calls = 0
        val sum = WkhushSpeakBridge.dispatch(line(0) + "\n" + line(1) + "\n" + line(2), { false },
            { calls++; "{\"ok\":true,\"spoken\":false}" })
        assertEquals(1, calls)
        assertEquals(0, sum.spoken)
        assertEquals(1, sum.failed)
        assertEquals(2, sum.skipped)
    }

    @Test fun aThrowingSpeakerNeverBreaksTheResult() {
        val result = JSONObject().put("ok", true).put("stderr", line(0))
        val out = WkhushSpeakBridge.afterWasm("wkhush", listOf("--speak"), result, { false }, { throw IllegalStateException("boom") })
        assertTrue(out.getBoolean("ok"))
        assertEquals(1, out.getJSONObject("wkhushSpeak").getInt("failed"))
    }

    @Test fun theSelfEchoFlagIsRecordedInTheAnswer() {
        val result = JSONObject().put("ok", true).put("stderr", line(0))
        val out = WkhushSpeakBridge.afterWasm("wkhush", listOf("--shorthand", "--jsonl", "--speak", "--self-echo"), result,
            { false }, { "{\"ok\":true}" })
        assertTrue(out.getJSONObject("wkhushSpeak").getBoolean("selfEcho"))
    }

    @Test fun noHookLinesMeansNoSpeech() {
        var calls = 0
        val sum = WkhushSpeakBridge.dispatch("wkhush: source=synth rows=0\nwkhush: cannot open the input file\n", { false },
            { calls++; "{\"ok\":true}" })
        assertEquals(0, calls)
        assertEquals(0, sum.events)
    }
}
