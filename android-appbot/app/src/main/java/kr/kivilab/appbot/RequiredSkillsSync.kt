package kr.kivilab.appbot

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Keeps the phone's copy of the gateway's required-skill list (GET /skills/required) and tells the gate when it has none. Started when the client registry
 * binds (so a direct client with no gateway connection is gated too): loads the last good copy, fetches a fresh one, and fetches again each time a call is
 * refused for want of the list. Release builds REQUIRE a list (fail closed); a debug build only enforces when `files/required-skills-enforce` exists.
 * A failed fetch keeps the previous list and records why, so the refusal can say "not received (reason)". A malformed answer counts as a failure.
 */
object RequiredSkillsSync {
    private const val URL = "https://wkappbot-mcp.kiexpert.workers.dev/skills/required"
    private const val FILE = "required-skills.json"
    private const val ENFORCE_FILE = "required-skills-enforce"
    private const val MAX = 16_384L
    private const val MIN_GAP_MS = 2_000L
    private val running = AtomicBoolean(false)
    @Volatile private var lastStartMs = 0L
    @Volatile private var app: Context? = null
    /** False in a debug build without `files/required-skills-enforce`: such a build neither loads nor fetches the list (CI emulator proofs run against the live Worker and must not be gated by it). */
    @Volatile private var enforcing = false
    private val client by lazy { OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build() }

    fun start(ctx: Context) {
        val c = ctx.applicationContext ?: ctx
        app = c
        val gate = ClientSessions.gate
        enforcing = !BuildConfig.DEBUG || File(c.filesDir, ENFORCE_FILE).exists()
        gate.listRequired = enforcing
        if (!enforcing) return
        gate.onListMissing = { refreshAsync() }
        load(c)
        refreshAsync()
    }

    fun load(ctx: Context) {
        if (!enforcing) return
        val text = runCatching { File(ctx.filesDir, FILE).takeIf { it.isFile && it.length() < MAX }?.readText() }.getOrNull() ?: return
        RequiredSkills.parse(text)?.let { ClientSessions.gate.setRequired(it) }
    }

    /** Fetches the list in the background (one at a time, at most once per 2 s). */
    fun refreshAsync(@Suppress("UNUSED_PARAMETER") ctx: Context? = null, @Suppress("UNUSED_PARAMETER") unused: OkHttpClient? = null) {
        val c = app ?: return
        if (!enforcing) return
        val now = System.currentTimeMillis()
        if (now - lastStartMs < MIN_GAP_MS || !running.compareAndSet(false, true)) return
        lastStartMs = now
        thread(name = "appbot-required-skills", isDaemon = true) {
            try { refresh(c) } catch (e: Exception) { ClientSessions.gate.setNotReceived("fetch failed: " + e.javaClass.simpleName) } finally { running.set(false) }
        }
    }

    private fun refresh(ctx: Context) {
        client.newCall(Request.Builder().url(URL).header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) { ClientSessions.gate.setNotReceived("fetch failed: HTTP ${r.code}"); return }
            val body = r.body ?: run { ClientSessions.gate.setNotReceived("fetch failed: empty answer"); return }
            if (body.contentLength() > MAX) { ClientSessions.gate.setNotReceived("fetch failed: answer too large"); return }
            val text = body.string()
            val list = if (text.length > MAX) null else RequiredSkills.parse(text)
            if (list == null) { ClientSessions.gate.setNotReceived("fetch failed: malformed list"); return }
            File(ctx.filesDir, FILE).writeText(text)
            ClientSessions.gate.setRequired(list)
        }
    }
}
