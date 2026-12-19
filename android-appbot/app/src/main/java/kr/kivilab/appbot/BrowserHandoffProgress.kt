package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Coarse, bounded status for one protected WebView handoff. Call on the UI thread.
 * The authenticated caller and per-request token must both match. No URL, page title,
 * form details, credentials, key presses or signals inferred from typed content.
 */
internal class BrowserHandoffProgress(private val now: () -> Long) {
    internal enum class Stage {
        REQUESTED, VISIBLE, OWNER_INTERACTING, NAVIGATION_STARTED, PAGE_READY,
        NAVIGATION_FAILED, OWNER_RETURNED, CANCELLED
    }

    companion object {
        private val safeTools = setOf(
            "browser_handoff_status", "a11y_windows", "ime_status", "core_status",
            "app_list", "perm_status", "app_settings_get", "apk_update_status"
        )

        fun redactStatusArgv(argv: List<String>): List<String> =
            if (argv.size in 3..4 && argv.take(2) == listOf("browser", "status") &&
                argv[2].matches(Regex("[a-f0-9]{64}"))) argv.toMutableList().also { it[2] = "redacted-handoff-token" }
            else argv

        // Only during the owner's explicit protected sign-in. Screen/IME, arbitrary shell,
        // aliases and unknown core tools cannot see or interact with the private page.
        fun permits(tool: String, argv: List<String> = emptyList()): Boolean {
            if (tool in safeTools) return true
            if (tool != "wkappbot_cli") return false
            return argv == listOf("a11y", "windows") || argv == listOf("ime", "status") ||
                (argv.size in 3..4 && argv.take(2) == listOf("browser", "status"))
        }
    }

    private data class Entry(val seq: Int, val stage: Stage)
    private data class Handoff(
        val caller: String,
        val token: String,
        val entries: ArrayDeque<Entry> = ArrayDeque(),
        var terminalAt: Long? = null,
        var navigationFailed: Boolean = false,
        var ownerInteracted: Boolean = false
    )

    private var handoff: Handoff? = null
    val active: Boolean get() = handoff?.let { it.terminalAt == null } == true

    fun begin(caller: String): String {
        check(!active)
        // Two random UUIDs, 64 hex characters. Existing session logging redacts long hex tokens
        // even when projected inside a nested MCP text block.
        val token = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "")
        handoff = Handoff(caller, token)
        record(Stage.REQUESTED)
        return token
    }

    fun record(stage: Stage) {
        val h = handoff?.takeIf { it.terminalAt == null } ?: return
        when (stage) {
            Stage.OWNER_INTERACTING -> {
                if (h.ownerInteracted) return
                h.ownerInteracted = true
            }
            Stage.NAVIGATION_STARTED -> h.navigationFailed = false
            Stage.NAVIGATION_FAILED -> h.navigationFailed = true
            Stage.PAGE_READY -> if (h.navigationFailed) return
            Stage.OWNER_RETURNED, Stage.CANCELLED -> h.terminalAt = now()
            else -> Unit
        }
        val last = h.entries.lastOrNull()
        if (last?.stage == stage) return
        h.entries.add(Entry((last?.seq ?: 0) + 1, stage))
        if (h.entries.size > 24) h.entries.removeFirst()
    }

    fun status(caller: String, token: String, after: Int): JSONObject? {
        val h = handoff ?: return null
        if (h.caller != caller || h.token != token) return null
        if (h.terminalAt?.let { now() - it > 10 * 60 * 1000 } == true) return null
        val events = JSONArray()
        h.entries.filter { it.seq > after }.forEach {
            events.put(JSONObject().put("sequence", it.seq).put("stage", it.stage.name.lowercase()))
        }
        return JSONObject().put("schemaVersion", 1).put("slot", 1)
            .put("ownerInControl", h.terminalAt == null).put("latestSequence", h.entries.last().seq)
            .put("eventsTruncated", after < h.entries.first().seq - 1).put("events", events)
            .put("authenticationVerified", false)
    }
}
