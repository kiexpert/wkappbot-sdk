package kr.kivilab.appbot

/**
 * TEMPORARY app implementations of wkappbot_cli verbs the signed JS core has not implemented yet (help, file, app list).
 * The app answers these directly, without calling the core: the core would only reply with its terminal
 * "unsupported command" error. When a core release implements one of these verbs, replace its app handling with plain
 * routing to the core: remove the verb here and its branch in McpServer.hostCliResult. Every other verb routes to the core.
 * `sh` is deliberately not listed: it stays closed.
 */
internal object HostCliRoute {
    fun isAppHandled(argv: List<String>): Boolean = when (argv.getOrNull(0)?.lowercase()) {
        "help" -> argv.size == 1
        "file" -> true
        "app" -> argv.getOrNull(1)?.lowercase() == "list"
        else -> false
    }
}
