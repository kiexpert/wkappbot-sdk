package kr.kivilab.appbot

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** "An utterance is in progress". Marked before the engine is asked, so a callback that arrives first is not overwritten. */
internal class SpeakingFlag {
    @Volatile var on = false

    /** Runs the engine call with the flag on; a refusal (false) or a throw clears it. */
    fun start(speak: () -> Boolean): Boolean {
        on = true
        var accepted = false
        try { accepted = speak() } finally { if (!accepted) on = false }
        return accepted
    }
}

/**
 * speak: the desktop `speak` verb on the phone. Reads text aloud through Android's TextToSpeech engine (no permission).
 * The answer never echoes the text. A phone without a usable engine answers a structured no_engine instead of hanging.
 */
object SpeakTool {
    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("speak", "Speak text aloud with the phone's text-to-speech engine (at most the engine's own limit, TextToSpeech.getMaxSpeechInputLength(); the answer reports it as maxCharacters). wait=true (default) returns when the speech has finished. stop=true silences what is being spoken.",
            JSONObject()
                .put("text", JSONObject().put("type", "string").put("description", "What to say"))
                .put("language", JSONObject().put("type", "string").put("description", "BCP-47 tag such as ko-KR or en-US; default the phone's language"))
                .put("rate", JSONObject().put("type", "number").put("description", "Speech rate 0.5..2.0, default 1.0"))
                .put("pitch", JSONObject().put("type", "number").put("description", "Speech pitch 0.5..2.0, default 1.0"))
                .put("volume", JSONObject().put("type", "number").put("description", "Playback volume 0..1, default 1.0"))
                .put("wait", JSONObject().put("type", "boolean").put("description", "Return after the speech finished (default true)"))
                .put("stop", JSONObject().put("type", "boolean").put("description", "Stop speaking now instead of speaking"))),
    )
    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile private var tts: TextToSpeech? = null
    private val done = ConcurrentHashMap<String, CountDownLatch>()
    private val failed = ConcurrentHashMap<String, Boolean>()
    private val speaking = SpeakingFlag()

    /** True while an utterance this tool started has not finished yet (a guard so a hook never talks over itself). */
    fun isSpeaking(): Boolean = speaking.on

    private fun err(code: String, msg: String) = JSONObject().put("ok", false).put("error", code).put("message", msg)

    /** A ready engine, created once on the main thread; null when none starts within 6 s. */
    private fun engine(ctx: Context): TextToSpeech? {
        tts?.let { return it }
        synchronized(lock) {
            tts?.let { return it }
            val ready = CountDownLatch(1)
            val ok = BooleanArray(1)
            var created: TextToSpeech? = null
            main.post {
                created = TextToSpeech(ctx.applicationContext) { status -> ok[0] = status == TextToSpeech.SUCCESS; ready.countDown() }
            }
            if (!ready.await(6, TimeUnit.SECONDS) || !ok[0]) { created?.shutdown(); return null }
            val e = created ?: return null
            e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { speaking.on = false; utteranceId?.let { done[it]?.countDown() } }
                @Deprecated("deprecated in API 21") override fun onError(utteranceId: String?) { speaking.on = false; if (utteranceId != null) { failed[utteranceId] = true; done[utteranceId]?.countDown() } }
            })
            tts = e
            return e
        }
    }

    fun call(ctx: Context, name: String, a: JSONObject): String? {
        if (name != "speak") return null
        return try { run(ctx, a).toString() } catch (e: Exception) { err("internal_error", e.javaClass.simpleName + ": " + (e.message ?: "")).toString() }
    }

    private fun run(ctx: Context, a: JSONObject): JSONObject {
        if (a.optBoolean("stop", false)) { speaking.on = false; tts?.stop(); return JSONObject().put("ok", true).put("stopped", true) }
        val text = a.optString("text", "")
        if (text.isBlank()) return err("invalid_arguments", "Give text.")
        // The only length limit reported is the platform's own, read at run time.
        val maxChars = TextToSpeech.getMaxSpeechInputLength()
        if (text.length > maxChars) return err("text_too_long", "The text-to-speech engine takes at most $maxChars characters; got ${text.length}.").put("maxCharacters", maxChars)
        val rate = if (a.has("rate")) a.optDouble("rate", 1.0).coerceIn(0.5, 2.0) else 1.0
        val pitch = if (a.has("pitch")) a.optDouble("pitch", 1.0).coerceIn(0.5, 2.0) else 1.0
        val volume = if (a.has("volume")) a.optDouble("volume", 1.0).coerceIn(0.0, 1.0) else 1.0
        val e = engine(ctx) ?: return err("no_engine", "No text-to-speech engine started on this phone (install or enable one in Settings > System > Languages > Text-to-speech).")
        val lang = a.optString("language", "").takeIf { it.isNotBlank() }
        if (lang != null) {
            val r = e.setLanguage(Locale.forLanguageTag(lang))
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) return err("language_unavailable", "The engine has no voice for $lang.")
        }
        e.setSpeechRate(rate.toFloat())
        e.setPitch(pitch.toFloat())
        val id = "appbot-" + System.nanoTime()
        val latch = CountDownLatch(1)
        done[id] = latch
        val t0 = System.currentTimeMillis()
        // volume is per utterance (KEY_PARAM_VOLUME); without it the call is exactly the old speak(text, ..., null, id)
        val params = if (a.has("volume")) Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.toFloat()) } else null
        val wait = a.optBoolean("wait", true)
        try {
            if (!speaking.start { e.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) == TextToSpeech.SUCCESS }) return err("speak_failed", "The engine refused the text.")
            if (!wait) return JSONObject().put("ok", true).put("queued", true).put("characters", text.length).put("maxCharacters", maxChars)
            val limit = minOf(90_000L, 10_000L + text.length * 120L)
            val finished = latch.await(limit, TimeUnit.MILLISECONDS)
            if (failed.remove(id) == true) return err("speak_failed", "The engine reported an error while speaking.")
            return JSONObject().put("ok", true).put("spoken", finished).put("characters", text.length).put("maxCharacters", maxChars).put("waitedMs", System.currentTimeMillis() - t0)
        } finally { done.remove(id); if (wait) speaking.on = false }
    }
}
