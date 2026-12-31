package kr.kivilab.appbot

import java.util.UUID

/**
 * Who a launched `wkhippo` speaks for. The host names the caller of the running tool call ([during]); each program it
 * starts gets a random token of its own ([issue]) and the app looks the caller up by it ([keyOf]). The child chooses
 * nothing: a token the app did not give out names nobody.
 */
internal object HippoCallers {
    private const val MAX = 256
    private val current = ThreadLocal<String?>()
    private val tokens = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX
    }

    /** Runs [block] as a tool call of [callerKey]; a blank key is nobody. */
    fun <T> during(callerKey: String?, block: () -> T): T {
        val before = current.get()
        current.set(callerKey?.takeIf { it.isNotBlank() })
        try { return block() } finally { current.set(before) }
    }

    /** A new token for one launch by the current caller, or null when no tool call is running on this thread. */
    @Synchronized fun issue(): String? {
        val key = current.get() ?: return null
        return UUID.randomUUID().toString().replace("-", "").also { tokens[it] = key }
    }

    @Synchronized fun keyOf(token: String?): String? = token?.let { tokens[it] }

    /** The launch has ended: its token names nobody from now on. */
    @Synchronized fun release(token: String?) { if (token != null) tokens.remove(token) }
}
