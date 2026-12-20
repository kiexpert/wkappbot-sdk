package kr.kivilab.appbot

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import kotlin.concurrent.thread

/**
 * Keeps the phone's copy of the gateway's required-skill list (GET /skills/required): loaded from the last good copy at start, refreshed on every gateway
 * connect and whenever a receipt names a list version the phone does not hold. A malformed answer is ignored; the previous list stays.
 */
object RequiredSkillsSync {
    private const val URL = "https://wkappbot-mcp.kiexpert.workers.dev/skills/required"
    private const val FILE = "required-skills.json"
    private const val MAX = 16_384L

    fun load(ctx: Context) {
        val text = runCatching { File(ctx.filesDir, FILE).takeIf { it.isFile && it.length() < MAX }?.readText() }.getOrNull() ?: return
        RequiredSkills.parse(text)?.let { ClientSessions.gate.setRequired(it) }
    }

    fun refreshAsync(ctx: Context, client: OkHttpClient) {
        val app = ctx.applicationContext
        thread(name = "appbot-required-skills", isDaemon = true) { runCatching { refresh(app, client) } }
    }

    private fun refresh(ctx: Context, client: OkHttpClient) {
        client.newCall(Request.Builder().url(URL).header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) return
            val body = r.body ?: return
            if (body.contentLength() > MAX) return
            val text = body.string()
            if (text.length > MAX) return
            val list = RequiredSkills.parse(text) ?: return
            File(ctx.filesDir, FILE).writeText(text)
            ClientSessions.gate.setRequired(list)
        }
    }
}
