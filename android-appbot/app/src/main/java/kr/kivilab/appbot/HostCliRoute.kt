package kr.kivilab.appbot

/**
 * wkappbot_cli verbs that only the Android host answers. The signed JS core's wkappbot_cli replies with a terminal
 * "unsupported command" for every verb it does not know, so these must be routed before CoreHost.callTool, or the
 * host handlers in McpServer.runCli are never reached.
 */
internal object HostCliRoute {
    fun isHostOnly(argv: List<String>): Boolean = when (argv.getOrNull(0)?.lowercase()) {
        "help" -> argv.size == 1
        "file" -> true
        "app" -> argv.getOrNull(1)?.lowercase() == "list"
        else -> false
    }
}
