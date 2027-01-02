package kr.kivilab.appbot

/**
 * Wake-up target of a recipient that only reads its messages when it is opened by hand (e.g. a chat app).
 * The recipient registers it with ai_recv; AppBot then types [text] into the app's input and presses send,
 * so the app runs its poll and the recipient fetches the real message with ai_recv.
 * [text] is the recipient's own fixed phrase. A message text never goes into the input: what is typed
 * there is sent as the device owner's own words.
 */
internal data class WakeTarget(val app: String, val input: String, val send: String, val text: String) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("app", app).put("input", input).put("send", send).put("text", text)

    companion object {
        /** A stored target, held to the same format as a new one; null when absent or malformed. */
        fun fromJson(o: org.json.JSONObject?): WakeTarget? = o?.let {
            parse(it.opt("app") as? String, it.opt("input") as? String, it.opt("send") as? String, it.opt("text") as? String, "")
        }

        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
        const val MAX_TEXT = 40
        /** A control's resource id, or its visible text, description or hint (Hangul and spaces included). */
        private fun validName(s: String) = s.length in 1..128 && s.isNotBlank() && s.none { it.isISOControl() }
        /** Null when any field is missing or malformed (format only). */
        fun parse(app: String?, input: String?, send: String?, text: String?, own: String): WakeTarget? {
            if (app == null || input == null || send == null || text == null) return null
            val phrase = text.trim()
            if (!app.matches(PACKAGE) || app.length > 250) return null
            if (!validName(input) || !validName(send)) return null
            if (phrase.length !in 1..MAX_TEXT || phrase.any { it.isISOControl() }) return null
            return WakeTarget(app, input, send, phrase)
        }
    }
}

/** At most one wake per recipient per interval (clock in ms); a refused wake leaves the queue untouched. */
internal class WakeDebounce(private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
                            private val intervalMs: Long = INTERVAL_MS) {
    private val last = HashMap<String, Long>()

    @Synchronized fun tryAcquire(key: String): Boolean {
        val now = clock()
        val before = last[key]
        if (before != null && now - before < intervalMs) return false
        last[key] = now
        if (last.size > 256) last.entries.removeAll { now - it.value >= intervalMs }
        return true
    }

    /** How long until [key] may be woken again. */
    @Synchronized fun remaining(key: String): Long = last[key]?.let { (it + intervalMs - clock()).coerceAtLeast(0) } ?: 0

    companion object { const val INTERVAL_MS = 60_000L }
}

/**
 * [WakeDebounce] that does not lose the last one: a wake refused inside the interval is asked once more when it ends, and runs
 * only if [wanted] still says so (something waits and the recipient is not polling).
 */
internal class TrailingWake(private val debounce: WakeDebounce, private val later: (Long, () -> Unit) -> Unit) {
    // The newest refused wake of each key: a later one replaces it, as the newest session is the one to wake.
    private val waiting = java.util.concurrent.ConcurrentHashMap<String, Pair<() -> Boolean, () -> Unit>>()

    fun offer(key: String, wanted: () -> Boolean, run: () -> Unit) {
        if (debounce.tryAcquire(key)) return run()
        if (waiting.put(key, wanted to run) != null) return
        later(debounce.remaining(key)) {
            val (stillWanted, last) = waiting.remove(key) ?: return@later
            if (stillWanted()) offer(key, stillWanted, last)
        }
    }
}

/**
 * A wake is tried again only when it is known that nothing was sent and the input is as it was. Everything else is final,
 * above all an unknown send result, which is never sent again. The last outcome is `wakeStatus` in ai_list.
 */
internal object WakeRetry {
    const val MAX_ATTEMPTS = 5
    const val DELAY_MS = 60_000L
    private val NOT_SENT = setOf("accessibility_unavailable", "not_launchable", "input_not_found", "input_ambiguous",
        "draft_clear_failed", "owner_typing", "type_rejected", "send_not_found", "send_rejected")
    fun retryable(outcome: String): Boolean = outcome in NOT_SENT
}

internal enum class WakeAction { TYPE_IN_PLACE, LAUNCH_THEN_TYPE }

internal object WakePolicy {
    /** The app is already visible: type in place. Otherwise launch it. Whatever Android answers (locked screen, refused launch) is the result. */
    fun decide(appVisible: Boolean): WakeAction = if (appVisible) WakeAction.TYPE_IN_PLACE else WakeAction.LAUNCH_THEN_TYPE
}
