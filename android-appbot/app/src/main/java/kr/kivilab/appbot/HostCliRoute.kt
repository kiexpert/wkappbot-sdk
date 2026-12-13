package kr.kivilab.appbot

import org.json.JSONObject

/**
 * TEMPORARY app fallback for wkappbot_cli verbs the signed JS core does not implement yet (help, file, app list).
 * The core always gets first say: the app answers one of these verbs only when the core's reply is its terminal
 * "unsupported command" error. Once a core release implements a verb, its real answer is returned as is and the
 * app never runs; remove the verb here (and its handler in McpServer.hostCliResult) when the core ships it.
 * `sh` is deliberately not listed: it stays closed.
 */
internal object HostCliRoute {
    fun isHostFallback(argv: List<String>): Boolean = when (argv.getOrNull(0)?.lowercase()) {
        "help" -> argv.size == 1
        "file" -> true
        "app" -> argv.getOrNull(1)?.lowercase() == "list"
        else -> false
    }

    /** True only for the core's own "unsupported command" error, so any other core answer (success or a real error) wins. */
    fun coreUnsupported(coreResult: JSONObject): Boolean {
        if (!coreResult.optBoolean("isError", false)) return false
        val text = coreResult.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        return text.startsWith("unsupported command:")
    }

    fun useAppFallback(argv: List<String>, coreResult: JSONObject): Boolean =
        isHostFallback(argv) && coreUnsupported(coreResult)
}
