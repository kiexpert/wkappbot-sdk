package kr.kivilab.appbot

/**
 * Pure rules for the home "recently used" activity cards: one uniform card list over live browser
 * slots, recently called features and per-AI sessions, sorted by last use (newest first) with the
 * stable card key as the deterministic tie-break. No Android types live here, so JVM unit tests
 * cover the whole plan: order, ties, the single seat per journal id, one-line labels that never
 * carry a password, a full URL query or a token, and the debounce/reorder gate.
 */
internal object ActivityCardCore {
    enum class Kind { SLOT, FEATURE, AI_SESSION }

    /** One card on the home strip. [key] is the stable Compose key (and the tie-break id for equal times). */
    data class Card(
        val key: String,
        val kind: Kind,
        val title: String,
        val state: String,
        val lastUsedAt: Long,
        val slot: Int? = null,
        val detail: String = "",
    )

    /** A live in-app browser slot: 1 = the SDK tab, 2..9 = the numbered tabs. [label] is the host only. */
    data class Slot(val slot: Int, val label: String, val status: TabStatus, val lastUsedAt: Long)

    /** The last call of one feature (속삭속기, browser_lens, wkhippo, wkadb, ...). */
    data class Feature(val feature: String, val label: String, val state: String, val lastUsedAt: Long)

    /** One AI session seat keyed by its journal id (the seat key ai_recv/ai_send/ai_ack already use). */
    data class Session(val journalId: String, val label: String, val state: String, val toolCount: Int, val lastUsedAt: Long)

    const val MIN_SLOT = 1
    const val MAX_SLOT = 9
    const val MAX_CARDS = 12
    /** A new order must stay stable this long before the cards re-sort (no flicker from a burst of updates). */
    const val REORDER_DEBOUNCE_MS = 300L
    const val MAX_LABEL_CHARS = 40
    const val MAX_STATE_CHARS = 20
    const val UNKNOWN_LABEL = "페이지"
    const val UNKNOWN_SESSION = "세션"

    fun slotKey(slot: Int): String = "slot:$slot"
    fun featureKey(feature: String): String = "feature:$feature"
    fun sessionKey(journalId: String): String = "session:$journalId"

    fun slotStatusText(status: TabStatus): String = when (status) {
        TabStatus.LOADING -> "로딩 중"
        TabStatus.LOGIN -> "로그인 필요"
        TabStatus.DONE -> "완료"
        TabStatus.FAILED -> "실패"
        TabStatus.HELD -> "사용자 조작 중"
    }

    fun sessionStateText(state: String): String = when (state.trim().lowercase()) {
        "running" -> "실행 중"
        "queued" -> "대기"
        "recent" -> "방금 사용"
        "idle" -> "유휴"
        else -> sanitize(state, MAX_STATE_CHARS)
    }

    /**
     * The slot a tap on [card] opens, or null when the card has no tap action. Only a live browser
     * tab card is a button; a feature card or an AI session card must not be clickable (no ripple,
     * no button role for a screen reader) because there is nothing for the tap to do.
     */
    fun tapSlot(card: Card): Int? =
        card.slot?.takeIf { card.kind == Kind.SLOT && it in MIN_SLOT..MAX_SLOT }

    /**
     * The feature a tool call belongs to, or null for everything else: only a short fixed family
     * key leaves here, never the tool's arguments. [argv] is a wkappbot_cli command line when the
     * call came through the CLI tool.
     */
    fun featureOf(tool: String, argv: List<String> = emptyList()): String? {
        val t = tool.trim().lowercase()
        if (t == "wkappbot_cli") {
            val v = argv.firstOrNull()?.trim()?.lowercase().orEmpty()
            return when (v) {
                "dictation" -> "dictation"
                "browser", "cdp" -> "browser"
                "hippo" -> "wkhippo"
                "wkadb", "adb" -> "wkadb"
                "lens", "browser_lens" -> "browser_lens"
                "exec" -> if (argv.getOrNull(1)?.equals("gh", ignoreCase = true) == true) "github" else null
                else -> null
            }
        }
        return when {
            t.contains("dictation") -> "dictation"
            t.contains("hippo") -> "wkhippo"
            t.contains("wkadb") -> "wkadb"
            t.contains("lens") -> "browser_lens"
            t.startsWith("browser") -> "browser"
            t.startsWith("a11y_") || t == "global_action" || t == "ime_type" || t == "ime_key" -> "a11y"
            t.startsWith("github") -> "github"
            else -> null
        }
    }

    fun featureLabel(feature: String): String = when (feature.trim()) {
        "dictation" -> "속삭속기"
        "browser" -> "브라우저"
        "browser_lens" -> "브라우저 렌즈"
        "wkhippo" -> "wkhippo"
        "wkadb" -> "wkadb"
        "a11y" -> "화면 조작"
        "github" -> "GitHub"
        else -> sanitize(feature, MAX_LABEL_CHARS)
    }

    /**
     * One safe line: line breaks become spaces, other control characters are dropped, URL user
     * info and query/fragment tails are removed, password/token-like pairs are erased, whitespace
     * collapses and the line is capped at [max]. Never returns a password, a full URL query, a
     * token value or a mail body.
     */
    fun sanitize(raw: String?, max: Int = MAX_LABEL_CHARS): String {
        if (raw.isNullOrEmpty()) return ""
        // Line breaks become spaces; controls and invisible format characters (zero-width, BiDi) are
        // dropped BEFORE any masking, so they can never split a keyword past a pattern or spoof a label.
        var t = raw.map { if (it == '\n' || it == '\r' || it == '\t') ' ' else it }
            .filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.joinToString("")
        t = t.replace(Regex("(?i)\\b([a-z][a-z0-9+.-]*://)[^\\s/@]+@")) { it.groupValues[1] }
        t = t.replace(Regex("(?i)\\b([a-z][a-z0-9+.-]*://[^\\s?#]+)[?#]\\S*")) { it.groupValues[1] }
        // Any query or fragment token is dropped (OAuth callbacks carry access_token in the #fragment).
        t = t.replace(Regex("\\S*[?#]\\S*"), " ")
        // key=value secrets: password, tokens, signatures, API keys, session ids, OTPs.
        t = t.replace(Regex("(?i)\\b(password|passwd|pwd|passcode|token|access_token|refresh_token|id_token|secret|apikey|api_key|session|sig|signature|auth|bearer|otp|cvc|cvv|code|key)=[^\\s&\"]*"), " ")
        // Bare credential shapes: GitHub tokens, OpenAI keys, Google API keys, JWTs.
        t = t.replace(Regex("\\b(gh[pousr]_[A-Za-z0-9]{6,}|github_pat_[A-Za-z0-9_]{6,}|sk-[A-Za-z0-9_-]{6,}|AIza[A-Za-z0-9_-]{6,}|eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_.-]*)\\b"), " ")
        t = t.replace(Regex("\\s+"), " ").trim()
        return t.take(max)
    }

    /**
     * The card list: browser slots, one seat per feature, one seat per journal id (duplicates
     * collapse to the newest, so one session never shows as two ghost cards), sorted by
     * [Card.lastUsedAt] descending and then by [Card.key] so equal times stay deterministic.
     */
    fun build(
        slots: List<Slot>,
        features: List<Feature>,
        sessions: List<Session>,
        limit: Int = MAX_CARDS,
    ): List<Card> {
        val out = ArrayList<Card>()
        for (s in slots) {
            if (s.slot !in MIN_SLOT..MAX_SLOT) continue
            val host = sanitize(s.label).ifEmpty { UNKNOWN_LABEL }
            out.add(Card(slotKey(s.slot), Kind.SLOT, "브라우저 ${s.slot} · $host", slotStatusText(s.status), s.lastUsedAt, slot = s.slot))
        }
        val featureSeats = LinkedHashMap<String, Feature>()
        for (f in features) {
            val id = f.feature.trim()
            if (id.isEmpty()) continue
            val prev = featureSeats[id]
            if (prev == null || f.lastUsedAt > prev.lastUsedAt) featureSeats[id] = f
        }
        for (f in featureSeats.values) {
            val id = f.feature.trim()
            val label = sanitize(f.label).ifEmpty { featureLabel(id) }
            val state = sanitize(f.state, MAX_STATE_CHARS).ifEmpty { "완료" }
            out.add(Card(featureKey(id), Kind.FEATURE, label, state, f.lastUsedAt, detail = "기능"))
        }
        val sessionSeats = LinkedHashMap<String, Session>()
        for (s in sessions) {
            val id = s.journalId.trim()
            if (id.isEmpty()) continue
            val prev = sessionSeats[id]
            if (prev == null || s.lastUsedAt > prev.lastUsedAt ||
                (s.lastUsedAt == prev.lastUsedAt && s.toolCount > prev.toolCount)) sessionSeats[id] = s
        }
        for (s in sessionSeats.values) {
            val id = s.journalId.trim()
            val label = sanitize(s.label).ifEmpty { "$UNKNOWN_SESSION ${id.takeLast(4)}" }
            val state = sessionStateText(s.state).ifEmpty { "유휴" }
            out.add(Card(sessionKey(id), Kind.AI_SESSION, label, state, s.lastUsedAt, detail = "도구 ${s.toolCount}회"))
        }
        return out.sortedWith(compareByDescending<Card> { it.lastUsedAt }.thenBy { it.key })
            .take(limit.coerceAtLeast(0))
    }

    /** True only when the visible order of stable keys changes: a badge or text refresh never reorders. */
    fun reorderNeeded(shown: List<Card>, next: List<Card>): Boolean =
        shown.map { it.key } != next.map { it.key }

    /**
     * Debounce gate: a snapshot that keeps the current key order applies at once (badge/text
     * refresh, no motion); a snapshot that would reorder the strip waits until the same order has
     * been stable for [windowMs], so a burst of source updates does not flicker the cards. Pure
     * timestamps ([now] in ms, monotonic), so JVM tests drive it directly.
     */
    class OrderGate(private val windowMs: Long = REORDER_DEBOUNCE_MS) {
        private var shown: List<Card> = emptyList()
        private var pending: List<Card>? = null
        private var pendingAt = 0L

        fun shown(): List<Card> = shown

        /** A fresh snapshot at [now]; returns the cards to render right now. */
        fun submit(now: Long, next: List<Card>): List<Card> {
            if (!reorderNeeded(shown, next)) {
                shown = next
                pending = null
                return shown
            }
            val held = pending
            if (held == null || held.map { it.key } != next.map { it.key }) {
                pending = next
                pendingAt = now
            }
            if (now - pendingAt >= windowMs) {
                shown = next
                pending = null
            }
            return shown
        }

        /** How long to wait before a pending order may apply; 0 when none is pending. */
        fun pendingMs(now: Long): Long =
            if (pending == null) 0L else (pendingAt + windowMs - now).coerceAtLeast(0L)
    }
}
