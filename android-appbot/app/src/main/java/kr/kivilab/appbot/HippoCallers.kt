package kr.kivilab.appbot

import java.util.UUID

/**
 * Who a launched `wkhippo` speaks for. Each program the running tool call starts gets a random token of its own ([issue])
 * and the app looks the caller's whole scope up by it ([scopeOf]). The child chooses nothing: a token the app did not give
 * out names nobody.
 */
internal object HippoCallers {
    private const val MAX = 256
    private val tokens = object : LinkedHashMap<String, CallerScope>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CallerScope>) = size > MAX
    }

    /** A new token for one launch by the current caller, or null when no tool call is running on this thread. */
    @Synchronized fun issue(): String? {
        val scope = CallerScope.current() ?: return null
        return UUID.randomUUID().toString().replace("-", "").also { tokens[it] = scope }
    }

    @Synchronized fun scopeOf(token: String?): CallerScope? = token?.let { tokens[it] }

    /** The launch has ended: its token names nobody from now on. */
    @Synchronized fun release(token: String?) { if (token != null) tokens.remove(token) }
}
