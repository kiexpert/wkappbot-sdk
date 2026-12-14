package kr.kivilab.appbot

/**
 * Wake-up target of a recipient that only reads its messages when it is opened by hand (e.g. a chat app).
 * The recipient registers it with ai_recv; AppBot then types [text] into the app's input and presses send,
 * so the app runs its poll and the recipient fetches the real message with ai_recv.
 * [text] is the recipient's own fixed phrase. A message text never goes into the input: what is typed
 * there is sent as the device owner's own words.
 */
internal data class WakeTarget(val app: String, val input: String, val send: String, val text: String) {
    companion object {
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
        private val ID = Regex("[A-Za-z0-9_.:/\\-]{1,128}")
        const val MAX_TEXT = 40
        /** Apps a registered caller may have woken. A caller can never point the phone's typing at any other app. */
        val ALLOWED_APPS = setOf("com.anthropic.aibo", "com.anthropic.claude")

        /** Null when any field is missing or malformed, or the app is not in [ALLOWED_APPS] (never AppBot itself). */
        fun parse(app: String?, input: String?, send: String?, text: String?, own: String): WakeTarget? {
            if (app == null || input == null || send == null || text == null) return null
            val phrase = text.trim()
            if (!app.matches(PACKAGE) || app.length > 250 || app == own || app !in ALLOWED_APPS) return null
            if (!input.matches(ID) || !send.matches(ID)) return null
            if (phrase.length !in 1..MAX_TEXT || phrase.any { it.isISOControl() }) return null
            return WakeTarget(app, input, send, phrase)
        }
    }
}

/** The registration lives in memory only: it is lost when the app restarts, and the recipient registers again with its next ai_recv. */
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

    companion object { const val INTERVAL_MS = 60_000L }
}

/** What the user already typed into the input ("" for an empty field, whose hint text is not content). */
internal fun wakeDraftOf(text: CharSequence?, showingHint: Boolean): String = if (showingHint) "" else text?.toString().orEmpty()

/**
 * A wake that did not send is tried again later, never dropped: the queue stays and the reason is listed on the recipient
 * (`wakeStatus` in ai_list). Only a failure after the phrase went out is final, since another try would send it twice.
 */
internal object WakeRetry {
    const val MAX_ATTEMPTS = 5
    const val DELAY_MS = 60_000L
    fun retryable(outcome: String): Boolean = outcome != "sent" && outcome != "draft_restore_failed"
}

internal enum class WakeAction { SKIP_LOCKED, TYPE_IN_PLACE, LAUNCH_THEN_TYPE, SKIP_USER_ACTIVE }

internal object WakePolicy {
    /** The phone has been left alone this long (no user click) before AppBot may bring the app up itself. */
    const val IDLE_MS = 60_000L

    /**
     * Locked or dark screen: never unlock or wake the screen, skip. App already visible: type in place,
     * nothing is switched. Otherwise bring the app up only when the user has been idle, else leave them be.
     */
    fun decide(locked: Boolean, screenOn: Boolean, appVisible: Boolean, idleMs: Long): WakeAction = when {
        locked || !screenOn -> WakeAction.SKIP_LOCKED
        appVisible -> WakeAction.TYPE_IN_PLACE
        idleMs >= IDLE_MS -> WakeAction.LAUNCH_THEN_TYPE
        else -> WakeAction.SKIP_USER_ACTIVE
    }
}
