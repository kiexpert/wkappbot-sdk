package kr.kivilab.appbot

import android.content.Context
import kr.kivilab.appbot.guard.LiteShellGate
import org.json.JSONObject

/** Defense in depth for existing command paths, not a sandbox or a shell execution API. */
internal object CoreCommandGate {
    private const val VERSION_COMMAND = "wkappbot version"
    private const val MAX_BYTES = 8192

    internal fun cliLine(argv: List<String>, shell: String?): String =
        shell ?: (listOf("wkappbot") + argv).joinToString(" ") { word ->
            if (word.isNotEmpty() && word.all { it in 'a'..'z' || it in 'A'..'Z' ||
                    it in '0'..'9' || it in "_-./:" }) word
            else "'" + word.replace("'", "'\\''") + "'"
        }

    private fun asset(ctx: Context) = LiteShellGate.Asset { ctx.assets.open("wkharness-lite.sh") }

    fun validate(ctx: Context, line: String, hook: LiteShellGate.Asset = asset(ctx)): String? {
        if (line.isBlank() || '\u0000' in line || line.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return "invalid command"
        }
        return try {
            LiteShellGate.evaluate(ctx.cacheDir, hook, line, ctx.filesDir)
        } catch (_: Exception) {
            "preflight unavailable"
        }
    }

    fun readVersion(ctx: Context): String? =
        read(ctx, VERSION_COMMAND, asset(ctx)) {
            CoreHost.callTool(ctx, "core_status", "{}")
        }

    /** The same helper is used by the Settings UI and by emulator instrumentation. */
    internal fun read(ctx: Context, command: String, hook: LiteShellGate.Asset,
                      callCore: () -> String?): String? {
        if (validate(ctx, command, hook) != null || command != VERSION_COMMAND) return null
        return runCatching {
            val reply = JSONObject(callCore() ?: return null)
            if (reply.optBoolean("isError", true)) return null
            val content = reply.getJSONArray("content").getJSONObject(0).getString("text")
            JSONObject(content).getString("coreVersion")
                .takeIf { it.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")) }
        }.getOrNull()
    }
}
