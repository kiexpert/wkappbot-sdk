package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

internal object McpIsolatedDiagnostic {
    const val META = "appbot/isolatedDiagnostic"

    enum class Isolation { NORMAL, DIAGNOSTIC, INVALID }

    /**
     * Opt-out of session-addressed mailbox side effects, never an authorization grant.
     * Only exact typed read-only diagnostics may request it; ordinary calls are unchanged.
     * No capability, source session, or caller identity is accepted from metadata.
     */
    fun classify(req: JSONObject?): Isolation {
        val params = req?.optJSONObject("params") ?: return Isolation.NORMAL
        val meta = params.optJSONObject("_meta") ?: return Isolation.NORMAL
        if (!meta.has(META)) return Isolation.NORMAL
        if (meta.opt(META) != true || req.opt("jsonrpc") != "2.0" ||
            req.opt("method") != "tools/call") return Isolation.INVALID
        val args = params.optJSONObject("arguments") ?: return Isolation.INVALID
        // Screen reading of AppBot's own window: exactly these two calls with exactly these arguments, and nothing else.
        if (params.opt("name") == "a11y_windows") return if (args.length() == 0) Isolation.DIAGNOSTIC else Isolation.INVALID
        if (params.opt("name") == "a11y_screenshot")
            return if (args.length() == 1 && ((args.opt("windowId") as? Int) ?: -1) >= 0) Isolation.DIAGNOSTIC else Isolation.INVALID
        if (params.opt("name") != "wkappbot_cli") return Isolation.INVALID
        if (args.keys().asSequence().any { it !in setOf("args", "budget") }) return Isolation.INVALID
        if (args.has("budget")) {
            val budget = (args.opt("budget") as? Number)?.toDouble() ?: return Isolation.INVALID
            if (!budget.isFinite() || budget % 1.0 != 0.0 ||
                budget < OutputBudget.MIN || budget > OutputBudget.MAX) return Isolation.INVALID
        }
        val argv = args.optJSONArray("args") ?: return Isolation.INVALID
        if (argv.length() != 2 || argv.opt(0) !is String || argv.opt(1) !is String) return Isolation.INVALID
        val first = argv.getString(0)
        val second = argv.getString(1)
        return if ((first == "apk-update" && second == "status") ||
            (first == "dictation" && second in setOf("status", "model-status", "review-status", "archive-status")) ||
            (first == "git" && second == "status"))
            Isolation.DIAGNOSTIC else Isolation.INVALID
    }
}
