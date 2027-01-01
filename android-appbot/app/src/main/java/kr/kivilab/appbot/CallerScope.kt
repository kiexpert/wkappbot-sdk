package kr.kivilab.appbot

/**
 * Who a call speaks for when it reads or writes recordings: the owner key of its token AND the client its session named at
 * `initialize` ([McpSessionIds.clientOf]), never anything the call itself says. [client] is the recordings folder name.
 * [session] is the verified session's record name; it is all that a caller of client [UNKNOWN] may read.
 *
 * [numbered] is false for a call that carries no session number. [key] is the one name background tasks and saved flows are kept under.
 *
 * This keeps apps apart by the name each one declared. It is no wall against a hostile holder of the same token, who can
 * declare any name at `initialize`.
 */
data class CallerScope(val owner: String, val client: String, val session: String?, val numbered: Boolean = true) {
    /** A client that named nothing is only its own session; every call without a number shares one scope. */
    val key: String get() = if (client == UNKNOWN && numbered) "$owner/$client/$session" else "$owner/$client"

    companion object {
        const val NUMBERLESS_NOTE = "this call has no Mcp-Session-Id: send initialize, then send the issued Mcp-Session-Id on every call"
        const val UNKNOWN = "unknown"
        private val running = ThreadLocal<CallerScope?>()

        /** The scope of the tool call running on this thread; null outside one, which reads nothing. */
        fun current(): CallerScope? = running.get()

        fun <T> during(scope: CallerScope?, block: () -> T): T {
            val before = running.get()
            running.set(scope)
            try { return block() } finally { running.set(before) }
        }
    }
}
