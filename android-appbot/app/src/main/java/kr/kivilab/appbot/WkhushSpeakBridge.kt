package kr.kivilab.appbot

import org.json.JSONObject

/**
 * `wkhush --speak` -> `SpeakTool` TTS bridge (opt-in, default OFF).
 *
 * wkhush writes one `WKHUSH_SPEAK syl id=<id> t=<seconds> votes=<n>` line to stderr per accepted syllable only
 * when `--speak` was given on its command line (experiments/wk-shorthand-cpp/tools/wkhush_cli.cpp, speak_hook).
 * `ExecTool.runWasm` hands a finished `exec wkhush ...` result here; when the arguments carry `--speak` the hook
 * lines are parsed and each syllable goes through the existing [SpeakTool] `speak` path (the phone's own
 * TextToSpeech engine). Any other run (`exec wkhush version`, `exec wkhush capi`, `--shorthand --jsonl` without
 * `--speak`, ...) is returned untouched.
 *
 * The 0.3.0 hook line carries no text (id/time/votes only; the C ABI has no syllable text either), so the adapter
 * whispers [DEFAULT_WHISPER_SYLLABLE] per accepted syllable. A later hook that appends `text=<words>` is spoken
 * as given after a strict clean/clamp ([MAX_TEXT_CHARS]); control characters never pass through and a newline can
 * never start a new event because the stderr is parsed line by line.
 *
 * Whisper tone preset: Android TTS has no whisper voice, so the closest is a calm, slower, lower voice at low
 * volume ([WHISPER_RATE], [WHISPER_PITCH], [WHISPER_VOLUME]).
 *
 * Loop guard: a phone without a TTS engine (SpeakTool answers `no_engine`) is ignored after one try and the run
 * still answers; an event is never spoken while SpeakTool is still talking ([SpeakTool.isSpeaking]) and a repeated
 * syllable id is spoken once. With `--self-echo`, wkhush itself drops its own voice from the accepted syllables
 * before the hook, so a self echo is not spoken back again; the flag is recorded as `selfEcho` in the answer.
 *
 * No Android type lives here, so every rule above is covered by the JVM unit test WkhushSpeakBridgeTest.
 */
internal object WkhushSpeakBridge {
    const val WKHUSH = "wkhush"
    const val SPEAK_FLAG = "--speak"
    const val SELF_ECHO_FLAG = "--self-echo"

    /** The soft syllable spoken for an accepted syllable when the hook line carries no `text=`. */
    const val DEFAULT_WHISPER_SYLLABLE = "속"

    const val MAX_TEXT_CHARS = 24
    const val MAX_LINE_CHARS = 200
    const val MAX_UTTERANCES = 8
    private const val MAX_PARSED_LINES = 4096

    const val WHISPER_RATE = 0.85
    const val WHISPER_PITCH = 0.90
    const val WHISPER_VOLUME = 0.35

    /** One parsed hook line. [text] is already cleaned and clamped; [trimmed] says the clean/clamp changed it. */
    data class HookEvent(val id: Long, val timeS: Double, val votes: Int, val text: String?, val trimmed: Boolean)

    class Summary(val events: Int, val spoken: Int, val skipped: Int, val failed: Int, val trimmed: Int) {
        fun toJson(): JSONObject = JSONObject()
            .put("events", events).put("spoken", spoken).put("skipped", skipped)
            .put("failed", failed).put("trimmed", trimmed)
    }

    /** True only for an explicit `exec wkhush ... --speak ...` run; every other run is left exactly as it was. */
    fun active(name: String, args: List<String>): Boolean = name == WKHUSH && args.contains(SPEAK_FLAG)

    /** The existing SpeakTool `speak` arguments for one hook event: the whisper preset, wait for each short word. */
    fun request(ev: HookEvent): JSONObject = JSONObject()
        .put("text", speechText(ev))
        .put("rate", WHISPER_RATE)
        .put("pitch", WHISPER_PITCH)
        .put("volume", WHISPER_VOLUME)
        .put("wait", true)

    fun speechText(ev: HookEvent): String = ev.text ?: DEFAULT_WHISPER_SYLLABLE

    /** One `WKHUSH_SPEAK` stderr line -> an event, or null when the line is not the exact hook shape. */
    fun parseLine(raw: String): HookEvent? {
        val line = raw.trimEnd('\r', '\u0007', ' ')
        if (line.length > MAX_LINE_CHARS || !line.startsWith("WKHUSH_SPEAK ")) return null
        val f = line.split(' ')
        if (f.size < 5 || f[0] != "WKHUSH_SPEAK" || f[1] != "syl") return null
        if (!f[2].startsWith("id=") || !f[3].startsWith("t=") || !f[4].startsWith("votes=")) return null
        val id = f[2].substring(3).toLongOrNull() ?: return null
        val timeS = f[3].substring(2).toDoubleOrNull() ?: return null
        if (!timeS.isFinite() || timeS < 0.0 || timeS > 86_400.0) return null
        val votes = f[4].substring(6).toIntOrNull() ?: return null
        if (votes < 0 || votes > 1_000_000) return null
        // Optional extension: text=<words> (the rest of the line). Any other extra field is left alone.
        var rawText: String? = null
        for (i in 5 until f.size) {
            if (f[i].startsWith("text=")) { rawText = f.subList(i, f.size).joinToString(" ").substring(5); break }
        }
        if (rawText == null) return HookEvent(id, timeS, votes, null, false)
        val (clean, changed) = cleanText(rawText)
        return HookEvent(id, timeS, votes, clean, changed)
    }

    /** Hook events in stderr order; lines that are not `WKHUSH_SPEAK` (the summary, BEL, junk) are skipped. */
    fun parseStderr(stderr: String): List<HookEvent> {
        if (stderr.isEmpty()) return emptyList()
        val out = ArrayList<HookEvent>()
        for (line in stderr.split('\n')) {
            if (out.size >= MAX_PARSED_LINES) break
            parseLine(line)?.let { out.add(it) }
        }
        return out
    }

    /**
     * Speaks the parsed events through [speak] (the SpeakTool `speak` call). Returns the counts for the answer.
     * A failing call (no engine, refused text, an utterance that timed out: `spoken:false`) ends the speech for this run after counting `failed`; every later
     * event is counted `skipped`, so a phone without TTS never waits once per syllable.
     */
    fun dispatch(stderr: String, isSpeaking: () -> Boolean, speak: (JSONObject) -> String?): Summary {
        val events = parseStderr(stderr)
        var spoken = 0
        var skipped = 0
        var failed = 0
        val seen = HashSet<Long>()
        var stopped = false
        for (ev in events) {
            if (stopped || spoken >= MAX_UTTERANCES) { skipped++; continue }
            if (!seen.add(ev.id)) { skipped++; continue }
            if (isSpeaking()) { skipped++; continue }
            val reply = try { speak(request(ev)) } catch (_: Throwable) { null }
            val ok = reply != null && runCatching { JSONObject(reply).let { it.optBoolean("ok", false) && it.optBoolean("spoken", true) } }.getOrDefault(false)
            if (ok) spoken++ else { failed++; stopped = true }
        }
        return Summary(events.size, spoken, skipped, failed, events.count { it.trimmed })
    }

    /**
     * Called by [ExecTool.runWasm] with the finished result. When [active], adds `wkhushSpeak` counts (never any
     * spoken text) to the result and speaks the hook events; otherwise returns [result] byte-for-byte unchanged.
     */
    fun afterWasm(name: String, args: List<String>, result: JSONObject,
                  isSpeaking: () -> Boolean, speak: (JSONObject) -> String?): JSONObject {
        if (!active(name, args)) return result
        val summary = try {
            dispatch(result.optString("stderr", ""), isSpeaking, speak)
        } catch (_: Throwable) {
            Summary(0, 0, 0, 1, 0)
        }
        return result.put("wkhushSpeak", summary.toJson().put("selfEcho", args.contains(SELF_ECHO_FLAG)))
    }

    /** Collapse whitespace, drop control characters, clamp to [MAX_TEXT_CHARS] code points; null when blank. */
    private fun cleanText(raw: String): Pair<String?, Boolean> {
        val sb = StringBuilder()
        var pendingSpace = false
        var modified = false
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == ' '.code || cp == '\t'.code || cp == 0x0b || cp == 0x0c || cp == 0x0d || cp == 0xa0) {
                if (cp != ' '.code || sb.isEmpty() || pendingSpace) modified = true
                if (sb.isNotEmpty()) pendingSpace = true
                continue
            }
            if (cp < 0x20 || cp == 0x7f) { modified = true; continue }
            if (pendingSpace) { sb.append(' '); pendingSpace = false }
            sb.appendCodePoint(cp)
        }
        if (pendingSpace) modified = true
        val clean = sb.toString()
        if (clean.isEmpty()) return null to true
        var count = 0
        var end = 0
        while (end < clean.length && count < MAX_TEXT_CHARS) {
            end += Character.charCount(clean.codePointAt(end))
            count++
        }
        val clamped = clean.substring(0, end).trimEnd()
        val changed = modified || end < clean.length || clamped != clean
        return clamped to changed
    }
}
