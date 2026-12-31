package kr.kivilab.appbot

/**
 * Pure rules for the browser slot notification cards: one slim progress notification per active
 * in-app browser slot, grouped under [GROUP_KEY] with one group summary. No Android types live
 * here, so JVM unit tests cover the whole plan: deterministic notification ids, the domain/title
 * cleaning (never a query string, user info or password), the status words and the state
 * transitions that decide what to post, replace and cancel.
 */
internal object BrowserSlotNotificationCore {
    /** Android Notification group key shared by every slot card and the group summary. */
    const val GROUP_KEY = "appbot_browser_slots"
    /** Preference file and key of the browser slot notifications opt-out switch. */
    const val PREFS = "browser_slots"
    const val KEY_ENABLED = "enabled"
    /** On by default (opt-out), like the mini browser lens: the owner asked for per-slot cards. */
    const val DEFAULT_ENABLED = true

    /** Notification id range: [SUMMARY_ID] for the group summary, [ID_BASE] + slot for each slot card. */
    const val ID_BASE = 7800
    const val SUMMARY_ID = ID_BASE
    const val MIN_SLOT = 1
    const val MAX_SLOT = 9

    const val MAX_HOST_CHARS = 45
    const val MAX_TITLE_CHARS = BrowserLensCore.MAX_TITLE_CHARS
    const val DATA_PAGE = "data page"
    const val UNKNOWN_HOST = "페이지"

    fun validSlot(slot: Int): Boolean = slot in MIN_SLOT..MAX_SLOT

    /** One deterministic notification id per slot: the same slot always replaces its own card. */
    fun idOf(slot: Int): Int {
        require(validSlot(slot)) { "browser slot must be $MIN_SLOT..$MAX_SLOT: $slot" }
        return ID_BASE + slot
    }

    /** The single group summary id; never equal to a slot card's id. */
    fun summaryId(): Int = SUMMARY_ID

    /**
     * The domain shown on a slot card, from the page address only: user info, path, query and
     * fragment never reach the card. A data: page has no domain and shows its fixed label.
     */
    fun hostOf(url: String?, fallbackLabel: String? = null): String {
        val u = url?.trim().orEmpty()
        if (u.isNotEmpty()) {
            val domain = BrowserLensCore.domainOf(u)
            if (domain.isNotEmpty()) return domain.take(MAX_HOST_CHARS)
            if (u.startsWith("data:", ignoreCase = true)) return DATA_PAGE
        }
        return cleanLine(fallbackLabel, MAX_HOST_CHARS)
    }

    /**
     * A page title made safe for a notification: URLs lose their user info and query/fragment
     * tail, control characters are dropped, whitespace collapses, and the line is capped. A
     * sensitive address (sign-in, payment, recovery) never shows a title at all.
     */
    fun titleOf(title: String?, url: String?): String? {
        if (title.isNullOrBlank()) return null
        if (BrowserLensCore.sensitiveUrlReason(url.orEmpty()) != null) return null
        var t = noControls(title)
        t = t.replace(Regex("(?i)\\b([a-z][a-z0-9+.-]*://)[^\\s/@]+@")) { it.groupValues[1] }
        t = t.replace(Regex("(?i)\\b([a-z][a-z0-9+.-]*://[^\\s?#]+)[?#]\\S*")) { it.groupValues[1] }
        t = t.replace(Regex("\\S*[?#]\\S*[=&]\\S*"), " ")
        t = t.replace(Regex("(?i)\\b(password|passwd|pwd|token|secret|otp|cvc|cvv)=[^\\s&]*"), " ")
        val line = BrowserLensCore.cleanTitle(t, masked = false, url.orEmpty())
        if (line.isEmpty() || line.equals(hostOf(url), ignoreCase = true)) return null
        return line
    }

    fun statusText(status: TabStatus): String = when (status) {
        TabStatus.LOADING -> "로딩 중"
        TabStatus.LOGIN -> "로그인 필요"
        TabStatus.DONE -> "완료"
        TabStatus.FAILED -> "실패"
        TabStatus.HELD -> "사용자 조작 중"
    }

    /** Card title: the slot number and the page's domain. */
    fun titleLine(slot: Int, host: String): String = "브라우저 $slot · ${host.ifBlank { UNKNOWN_HOST }}"

    /** Card text: what the slot is doing, with the cleaned page title when there is one. */
    fun textLine(status: TabStatus, title: String?): String {
        val clean = cleanLine(title, MAX_TITLE_CHARS)
        return if (clean.isEmpty()) statusText(status) else "${statusText(status)} · $clean"
    }

    /** Group summary line, or null when no slot is active. */
    fun summaryText(slots: Collection<Slot>): String? {
        if (slots.isEmpty()) return null
        val counts = slots.groupingBy { it.status }.eachCount()
        val parts = ArrayList<String>()
        parts.add("브라우저 탭 ${slots.size}개")
        for (s in listOf(TabStatus.LOADING, TabStatus.LOGIN, TabStatus.DONE, TabStatus.FAILED, TabStatus.HELD)) {
            counts[s]?.let { parts.add("${statusText(s)} $it") }
        }
        return parts.joinToString(" · ")
    }

    data class Slot(val slot: Int, val host: String, val title: String?, val status: TabStatus)
    data class State(val slots: Map<Int, Slot> = emptyMap())

    sealed class Event {
        /** The slot's page changed (loading, sign-in needed, done, failed); replaces its card. */
        data class Changed(val slot: Slot) : Event()
        /** The slot's tab closed: its card is cancelled and the summary is refreshed. */
        data class Closed(val slot: Int) : Event()
        /** Notifications switched off: every card and the summary are cancelled. */
        object Cleared : Event()
    }

    /** What the Android side must do after [event]: cancel these ids, post these slots, show/clear summary. */
    data class Change(val state: State, val cancel: List<Int>, val post: List<Slot>, val summary: String?)

    fun apply(state: State, event: Event): Change = when (event) {
        is Event.Changed -> {
            if (!validSlot(event.slot.slot)) Change(state, emptyList(), emptyList(), summaryText(state.slots.values))
            else {
                val next = state.copy(slots = state.slots + (event.slot.slot to event.slot))
                Change(next, emptyList(), listOf(event.slot), summaryText(next.slots.values))
            }
        }
        is Event.Closed -> {
            val next = state.copy(slots = state.slots - event.slot)
            val cancel = if (validSlot(event.slot)) listOf(idOf(event.slot)) else emptyList()
            Change(next, cancel, emptyList(), summaryText(next.slots.values))
        }
        Event.Cleared -> Change(State(), listOf(summaryId()) + state.slots.keys.filter(::validSlot).sorted().map(::idOf),
            emptyList(), null)
    }

    fun reduce(state: State, event: Event): State = apply(state, event).state

    private fun cleanLine(raw: String?, max: Int): String =
        noControls(raw.orEmpty()).replace(Regex("\\s+"), " ").trim().take(max)

    /** Keeps a single line: line breaks and tabs become spaces, other control characters are dropped. */
    private fun noControls(s: String): String =
        s.map { if (it == '\n' || it == '\r' || it == '\t') ' ' else it }.filter { !it.isISOControl() }.joinToString("")
}
