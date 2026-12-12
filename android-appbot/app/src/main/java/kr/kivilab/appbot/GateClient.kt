package kr.kivilab.appbot

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * The app side of the Worker's app gate (services/wksig README "App gate"). While running, this holds `GET /v1/stream` of the owner's bell with the pairing
 * token of THIS app (a pairing created with scope gate.answer), and for every `event: gate` frame (a tool call that landed on the Cloudflare Worker) it runs
 * harness-core and answers `POST /v1/gate/response {requestId, verdict, text, skill}`. The Worker waits at most 1500 ms, so a slow or absent answer simply
 * lets the Worker's own verdict stand. The token is stored encrypted (EncryptedSharedPreferences) only while the gate is on, and cleared by [stop].
 */
object GateClient {
    private const val FILE = "appbot_gate"
    private const val KEY_BASE = "base_url"
    private const val KEY_TOKEN = "token"
    @Volatile private var worker: Thread? = null
    @Volatile private var connected = false
    @Volatile private var answered = 0

    private fun prefs(ctx: Context): SharedPreferences = EncryptedSharedPreferences.create(
        ctx, FILE, MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV, EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    fun status(): JSONObject = JSONObject().put("running", worker?.isAlive == true).put("connected", connected).put("answered", answered)

    /** Saves the pairing (https only) and starts the stream thread; a previous one is replaced. The token never leaves the encrypted prefs and the stream request. */
    fun start(ctx: Context, baseUrl: String, token: String): JSONObject {
        val base = baseUrl.trim().trimEnd('/')
        if (!base.startsWith("https://") || token.isBlank()) return JSONObject().put("ok", false).put("error", "invalid_arguments")
        prefs(ctx).edit().putString(KEY_BASE, base).putString(KEY_TOKEN, token.trim()).apply()
        run(ctx.applicationContext, base, token.trim())
        return JSONObject().put("ok", true).put("gate", status())
    }

    /** Resume after a process start when the owner turned the gate on earlier. */
    fun resume(ctx: Context) {
        val p = runCatching { prefs(ctx) }.getOrNull() ?: return
        val b = p.getString(KEY_BASE, null); val t = p.getString(KEY_TOKEN, null)
        if (!b.isNullOrBlank() && !t.isNullOrBlank() && worker?.isAlive != true) run(ctx.applicationContext, b, t)
    }

    fun stop(ctx: Context): JSONObject {
        worker?.interrupt(); worker = null; connected = false
        runCatching { prefs(ctx).edit().clear().apply() }
        return JSONObject().put("ok", true).put("gate", status())
    }

    private fun run(ctx: Context, base: String, token: String) {
        worker?.interrupt()
        worker = Thread({ loop(ctx, base, token) }, "appbot-gate").also { it.isDaemon = true; it.start() }
    }

    private fun loop(ctx: Context, base: String, token: String) {
        var backoff = 1000L
        while (!Thread.currentThread().isInterrupted) {
            try {
                val c = URL("$base/v1/stream").openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 70_000; c.instanceFollowRedirects = false
                c.setRequestProperty("authorization", "Bearer $token"); c.setRequestProperty("accept", "text/event-stream")
                if (c.responseCode != 200) throw java.io.IOException("stream status " + c.responseCode)
                connected = true; backoff = 1000L
                val parser = SseParser { event, data -> if (event == "gate") handle(ctx, base, token, data) }
                c.inputStream.bufferedReader().use { r: BufferedReader -> while (true) { val l = r.readLine() ?: break; parser.feed(l) } }
            } catch (_: InterruptedException) { return } catch (_: Exception) { /* reconnect */ }
            connected = false
            try { Thread.sleep(backoff) } catch (_: InterruptedException) { return }
            backoff = minOf(backoff * 2, 30_000L)
        }
    }

    private fun handle(ctx: Context, base: String, token: String, data: String) {
        val answer = answerFor(ctx, data) ?: return
        runCatching {
            val c = URL("$base/v1/gate/response").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 4000; c.readTimeout = 4000
            c.setRequestProperty("authorization", "Bearer $token"); c.setRequestProperty("content-type", "application/json")
            c.outputStream.use { it.write(answer.toString().toByteArray()) }
            c.responseCode; c.disconnect(); answered++
        }
    }

    /** Pure core of a gate answer: the frame's JSON -> the response body, judged by harness-core with the frame's recent rows. Null when the frame is not a usable gate_request. */
    fun answerFor(ctx: Context?, data: String): JSONObject? = runCatching {
        val f = JSONObject(data)
        if (f.optString("type") != "gate_request") return null
        val requestId = f.getString("requestId")
        val caller = f.optJSONObject("caller")?.let { Caller(it.optString("label").ifEmpty { null }, null, null, null) } ?: Caller()
        val rows = f.optJSONArray("recentRows")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
        val v = HarnessCore.decide(ctx, f.getString("tool"), f.optJSONObject("args") ?: JSONObject(), caller, rows)
        JSONObject().put("requestId", requestId).put("verdict", v.verdict).put("text", v.text).put("skill", v.skill ?: JSONObject.NULL)
    }.getOrNull()
}

/** Minimal Server-Sent-Events line parser: `event:` and `data:` lines, a blank line dispatches, `:` comments are ignored. */
class SseParser(private val onEvent: (event: String, data: String) -> Unit) {
    private var event = "message"; private val data = StringBuilder()
    fun feed(line: String) {
        when {
            line.isEmpty() -> { if (data.isNotEmpty()) onEvent(event, data.toString()); event = "message"; data.setLength(0) }
            line.startsWith(":") -> {}
            line.startsWith("event:") -> event = line.substring(6).trim()
            line.startsWith("data:") -> { if (data.isNotEmpty()) data.append('\n'); data.append(line.substring(5).removePrefix(" ")) }
        }
    }
}
