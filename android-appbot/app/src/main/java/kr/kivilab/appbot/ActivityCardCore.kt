package kr.kivilab.appbot

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure rules for the home "recently used" vertical feed: live browser tabs (slot 1..9), recently
 * called features and AI sessions, sorted by last activity (newest first) with the stable card key
 * as the deterministic tie-break. A session is one card per (client, session id) -- the same AI
 * conversation across reconnects stays one card, and an initialize-only connection with no tool
 * call never becomes a card. No Android types live here, so JVM unit tests cover the whole plan:
 * order, ties, grouping, one-line labels that never carry a password, a full URL query or a token,
 * the debounce gate and the tap/double-tap gesture state machine (pin on top for a few seconds,
 * full-screen intervention on double tap).
 */
internal object ActivityCardCore {
    enum class Kind { SLOT, FEATURE, AI_SESSION }

    /** One recent call of a session: only the tool family label, success and time -- never arguments or results. */
    data class CallNote(val tool: String, val ok: Boolean, val atMs: Long)

    /** One card on the home feed. [key] is the stable Compose key (and the tie-break id for equal times). */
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

    /**
     * One AI session seat: grouped by the authenticated pairing scope, the client (the caller
     * folder) and its session id -- the AI app's own session id (`claudeSessionId`) when the client
     * sends one, else the hashed MCP session number. Two pairings declaring the same client/session
     * strings never merge. [notifyId]/[notifyOwner]/[notifySession] are the mailbox address and its
     * exact (owner pairing, mailbox session) binding the owner's notice box verifies before sending
     * (never shown on a card).
     */
    data class Session(
        val scope: String,
        val client: String,
        val sessionId: String,
        val label: String,
        val state: String,
        val toolCount: Int,
        val lastUsedAt: Long,
        val lastTool: String = "",
        val recent: List<CallNote> = emptyList(),
        val notifyId: String? = null,
        val notifyOwner: String? = null,
        val notifySession: String? = null,
    )

    const val MIN_SLOT = 1
    const val MAX_SLOT = 9
    const val MAX_CARDS = 12
    /** A new order must stay stable this long before the feed re-sorts (no flicker from a burst of updates). */
    const val REORDER_DEBOUNCE_MS = 300L
    /** Single tap pins a card on top for this long; a re-tap or the timeout releases the pin. */
    const val PIN_MS = 5_000L
    const val MAX_LABEL_CHARS = 40
    const val MAX_STATE_CHARS = 20
    const val UNKNOWN_LABEL = "페이지"
    const val UNKNOWN_SESSION = "세션"

    /**
     * Collision-free key encoding of one opaque identifier part (RFC 3986 style percent-encoding of
     * the UTF-8 bytes): unreserved `A-Z a-z 0-9 - . _` stay as they are, every other byte including
     * `%` itself becomes `%XX`. Two different identifiers never collapse to the same key part (no
     * mapping of different punctuation to one `_`, no truncation), and an internal identifier is
     * never passed through the display sanitizer.
     */
    private fun keyPart(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (b in raw.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val keep = (c >= 'a'.code && c <= 'z'.code) || (c >= 'A'.code && c <= 'Z'.code) ||
                (c >= '0'.code && c <= '9'.code) || c == '-'.code || c == '.'.code || c == '_'.code
            if (keep) sb.append(c.toChar()) else sb.append('%').append("%02X".format(c))
        }
        return sb.toString()
    }

    /** The stable key of a browser tab card: `tab:<slot>`. */
    fun tabKey(slot: Int): String = "tab:$slot"
    fun featureKey(feature: String): String = "feature:${keyPart(feature)}"
    /**
     * The stable key of an AI session card: `session:<pairing scope>:<client>:<id>` (or
     * `session:<client>:<id>` when no scope is given). The pairing scope keeps two authenticated
     * pairings that declare the same client and session id on two separate cards.
     */
    fun sessionKey(scope: String, client: String, sessionId: String): String {
        val s = keyPart(scope)
        val c = keyPart(client).ifEmpty { "unknown" }
        val id = keyPart(sessionId).ifEmpty { "unknown" }
        return if (s.isEmpty()) "session:$c:$id" else "session:$s:$c:$id"
    }
    fun sessionKey(client: String, sessionId: String): String = sessionKey("", client, sessionId)
    fun sessionKey(session: Session): String = sessionKey(session.scope, session.client, session.sessionId)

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

    /** A short safe label of one tool call: the feature family label, else the sanitized tool name. */
    fun toolLabel(tool: String, argv: List<String> = emptyList()): String {
        val feature = featureOf(tool, argv)
        if (feature != null) return featureLabel(feature)
        return sanitize(tool, MAX_LABEL_CHARS).ifEmpty { "도구" }
    }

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

    /** Card title of one session: the client label plus a 4-character session tail so two sessions of one AI stay distinct. */
    fun sessionTitle(label: String, sessionId: String): String {
        val base = sanitize(label).ifEmpty { UNKNOWN_SESSION }
        // Display only: the tail is taken from the display-sanitized id, never from the internal key encoding.
        val tail = sanitize(sessionId, 128).takeLast(4)
        return sanitize(if (tail.isEmpty()) base else "$base · $tail", MAX_LABEL_CHARS).ifEmpty { UNKNOWN_SESSION }
    }

    /** Clock time of a card (local timezone) for the row's right edge: `HH:mm`. */
    fun clockText(atMs: Long): String =
        if (atMs <= 0L) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(atMs))

    /**
     * The card list: browser slots (one `tab:<slot>` card), one seat per feature family and one
     * seat per (client, session id) -- duplicates collapse to the newest, so one session never
     * shows as two ghost cards. A session with no tool call yet (an initialize-only connection)
     * never becomes a card. Sorted by [Card.lastUsedAt] descending and then by [Card.key] so
     * equal times stay deterministic.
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
            out.add(Card(tabKey(s.slot), Kind.SLOT, "브라우저 ${s.slot} · $host", slotStatusText(s.status), s.lastUsedAt, slot = s.slot))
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
            val sid = s.sessionId.trim()
            if (sid.isEmpty()) continue
            // Orphan/empty sessions (initialize only, no call running or finished) are never cards.
            if (s.toolCount <= 0 && s.state.trim().lowercase() != "running") continue
            val key = sessionKey(s)
            val prev = sessionSeats[key]
            if (prev == null || s.lastUsedAt > prev.lastUsedAt ||
                (s.lastUsedAt == prev.lastUsedAt && s.toolCount > prev.toolCount)) sessionSeats[key] = s
        }
        for (s in sessionSeats.values) {
            val key = sessionKey(s)
            val title = sessionTitle(s.label, s.sessionId)
            val state = sessionStateText(s.state).ifEmpty { "유휴" }
            val recent = sanitize(s.lastTool, MAX_LABEL_CHARS)
            val detail = if (recent.isEmpty()) "도구 ${s.toolCount}회" else "도구 ${s.toolCount}회 · 최근 $recent"
            out.add(Card(key, Kind.AI_SESSION, title, state, s.lastUsedAt, detail = detail))
        }
        return out.sortedWith(compareByDescending<Card> { it.lastUsedAt }.thenBy { it.key })
            .take(limit.coerceAtLeast(0))
    }

    /** True only when the visible order of stable keys changes: a badge or text refresh never reorders. */
    fun reorderNeeded(shown: List<Card>, next: List<Card>): Boolean =
        shown.map { it.key } != next.map { it.key }

    /** Where a double tap on [card] leads: a browser slot opens full screen, an AI session opens its intervention view. */
    sealed class FullscreenTarget {
        data class Slot(val slot: Int) : FullscreenTarget()
        data class Session(val key: String) : FullscreenTarget()
    }

    fun fullscreenTarget(card: Card): FullscreenTarget? = when (card.kind) {
        Kind.SLOT -> card.slot?.takeIf { it in MIN_SLOT..MAX_SLOT }?.let { FullscreenTarget.Slot(it) }
        Kind.AI_SESSION -> FullscreenTarget.Session(card.key).takeIf { card.key.startsWith("session:") }
        Kind.FEATURE -> null
    }

    /**
     * Gesture state machine of the activity feed (pure timestamps, monotone [now] in ms):
     *  - single tap pins that card on the top for [pinMs] so newer activity never pushes it down;
     *    a second tap on the pinned card, a tap on another card, or the timeout releases it;
     *  - double tap never pins; it asks to open the card's full-screen view (slot or session);
     *  - [arrange] puts a live, unexpired pin first and leaves the other cards in their order.
     */
    class CardInteraction(private val pinMs: Long = PIN_MS) {
        sealed class Tap {
            data class Pinned(val key: String?, val untilMs: Long) : Tap()
            data class OpenFullscreen(val key: String) : Tap()
            data object None : Tap()
        }

        private var key: String? = null
        private var until = 0L

        /** The pinned card key right now, after dropping an expired pin; null when nothing is pinned. */
        fun pinned(now: Long): String? {
            if (key != null && now >= until) { key = null; until = 0L }
            return key
        }

        fun pinnedUntil(now: Long): Long = if (pinned(now) == null) 0L else until

        /** Single tap: pin [tapped] on top for [pinMs]; tapping the already pinned card releases it. */
        fun onSingleTap(tapped: String, now: Long): Tap {
            if (pinned(now) == tapped) { key = null; until = 0L } else { key = tapped; until = now + pinMs }
            return Tap.Pinned(key, if (key == null) 0L else until)
        }

        /** Double tap: opens [card]'s full-screen view when it has one; the pin state is only expired, never set. */
        fun onDoubleTap(card: Card, now: Long): Tap {
            pinned(now)
            return if (fullscreenTarget(card) != null) Tap.OpenFullscreen(card.key) else Tap.None
        }

        /** How long until the pin expires; 0 when nothing is pinned. */
        fun remainingMs(now: Long): Long = if (pinned(now) == null) 0L else (until - now).coerceAtLeast(0L)

        /**
         * The cards to render: the live pinned card first, then every other card in its given
         * order. A pin whose card is gone (tab closed, session stale) is dropped here.
         */
        fun arrange(cards: List<Card>, now: Long): List<Card> {
            val p = pinned(now) ?: return cards
            val hit = cards.firstOrNull { it.key == p }
            if (hit == null) { key = null; until = 0L; return cards }
            return listOf(hit) + cards.filter { it.key != p }
        }
    }

    /**
     * Debounce gate: a snapshot that keeps the current key order applies at once (badge/text
     * refresh, no motion); a snapshot that would reorder the feed waits until the same order has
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
