package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Focusless notification event gate. The notification listener reports ONLY the package a notification came from; this gate keeps ONLY the event
 * facts — never a title, text, screen content, account number or password (there is no field for any of them). Three stages:
 *  1. ON-LOAD SUBSCRIPTION: a verified MCP session registers its rules (package + ruleId) first. Every event read or detail read of a session
 *     that has not subscribed (or whose subscription expired) is refused with `subscription_required`, and no event is ever delivered to it.
 *  2. EVENT FACTS ONLY: each delivered event is exactly `{event:"notification_arrived", package, ruleId, seq, ts}`.
 *  3. GATED READ-ONLY DETAIL: reading the recent list or one event goes through the same subscription gate and is read-only; the original text
 *     is never held here, so a detail answer states `contentIncluded:false`.
 *
 * Memory only: one fixed-size ring buffer per session (oldest evicted first); nothing is written to logs, files or a database, and the buffer is
 * gone when the process exits. This gate never grants or bypasses the owner's system Notification access switch (Settings > Notification access):
 * until the owner turns it on, the listener receives nothing. Pure Kotlin (no Android types) so it is unit-tested on the JVM.
 */
class NotificationEventGate(
    private val clock: () -> Long = System::currentTimeMillis,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val ttlMs: Long = SUBSCRIPTION_TTL_MS,
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
        require(ttlMs > 0) { "ttlMs must be positive" }
    }

    /** One subscription rule: notifications from [packageName] fire an event carrying [ruleId]. */
    class Rule(val ruleId: String, val packageName: String) {
        fun toJson(): JSONObject = JSONObject().put("ruleId", ruleId).put("package", packageName)
    }

    /** One delivered event: facts only. There is deliberately no title/text/content field. */
    class Event(val packageName: String, val ruleId: String, val seq: Long, val ts: Long) {
        fun toJson(): JSONObject = JSONObject()
            .put("event", EVENT_NAME)
            .put("package", packageName)
            .put("ruleId", ruleId)
            .put("seq", seq)
            .put("ts", ts)
    }

    private class Session(val rules: List<Rule>, val expiresAt: Long) {
        val ring = ArrayDeque<Event>()
        var nextSeq = 1L
    }

    private val sessions = HashMap<String, Session>()

    /** Told each delivered event and the session it is for. */
    @Volatile var listener: ((String, Event) -> Unit)? = null

    /**
     * Stage 1 — the on-load subscription. Registers (or replaces) the rules of a verified MCP session and starts its expiry; replacing a session's
     * subscription starts a fresh ring buffer. Refuses without a verified session id or with any invalid rule.
     */
    @Synchronized fun subscribe(session: String?, rules: List<Rule>, forMs: Long = ttlMs): JSONObject {
        if (session.isNullOrBlank()) return refusal("session_required", "A notification subscription needs a verified MCP session id.")
        if (rules.isEmpty() || rules.any { !RULE_ID.matches(it.ruleId) || !PACKAGE.matches(it.packageName) })
            return refusal("invalid_rule", "Each rule needs a ruleId (letters, digits, . _ -, up to 64) and a packageName (e.g. com.example.app).")
        val valid = rules.distinctBy { it.ruleId to it.packageName }
        if (valid.size > MAX_RULES) return refusal("too_many_rules", "At most $MAX_RULES rules per session.")
        purge()
        if (session !in sessions && sessions.size >= MAX_SESSIONS) evictOldest()
        val expiresAt = clock() + forMs
        sessions[session] = Session(valid, expiresAt)
        return JSONObject().put("ok", true).put("subscribed", true).put("readOnly", true)
            .put("rules", JSONArray(valid.map { it.toJson() }))
            .put("expiresAt", expiresAt).put("ttlMs", forMs).put("contentStored", false)
    }

    /**
     * Stage 2 — called by the notification listener with the package name ONLY (never the title or text). Delivers
     * `{event:"notification_arrived", package, ruleId, seq, ts}` to each active subscription whose rule allows the package; a package no subscribed
     * rule allows is ignored. Returns the delivered event facts (empty when nothing matched).
     */
    fun record(packageName: String): List<JSONObject> {
        val told = ArrayList<Pair<String, Event>>()
        val delivered = collect(packageName, told)
        // Outside the gate's lock: a listener takes its own locks, and their holders also call into this gate.
        for ((session, event) in told) listener?.invoke(session, event)
        return delivered
    }

    @Synchronized private fun collect(packageName: String, told: MutableList<Pair<String, Event>>): List<JSONObject> {
        if (!PACKAGE.matches(packageName)) return emptyList()
        purge()
        val ts = clock()
        val delivered = ArrayList<JSONObject>()
        for ((session, s) in sessions) {
            for (rule in s.rules) {
                if (rule.packageName != packageName) continue
                val event = Event(packageName, rule.ruleId, s.nextSeq++, ts)
                s.ring.addLast(event)
                while (s.ring.size > capacity) s.ring.removeFirst()
                delivered.add(event.toJson())
                told.add(session to event)
            }
        }
        return delivered
    }

    /** The gate: ok:true with this session's subscription state, or ok:false/error:"subscription_required" when it has not subscribed or expired. */
    @Synchronized fun checkSubscription(session: String?): JSONObject {
        purge()
        val s = session?.takeIf { it.isNotBlank() }?.let { sessions[it] } ?: return refusal(SUBSCRIPTION_REQUIRED, REMEDY)
        return JSONObject().put("ok", true).put("subscribed", true)
            .put("rules", JSONArray(s.rules.map { it.toJson() }))
            .put("expiresAt", s.expiresAt).put("retained", s.ring.size).put("capacity", capacity)
    }

    /** Stage 3 — read-only recent event facts of [session], newest last. Refused with `subscription_required` unless subscribed. */
    @Synchronized fun recent(session: String?, limit: Int = DEFAULT_LIMIT): JSONObject {
        purge()
        val s = session?.takeIf { it.isNotBlank() }?.let { sessions[it] } ?: return refusal(SUBSCRIPTION_REQUIRED, REMEDY)
        val n = limit.coerceIn(1, capacity)
        val events = s.ring.toList().takeLast(n)
        return JSONObject().put("ok", true).put("readOnly", true).put("contentIncluded", false)
            .put("events", JSONArray(events.map { it.toJson() }))
            .put("count", events.size).put("retained", s.ring.size)
    }

    /** Stage 3 — one retained event by [seq] (within this session's buffer), read-only and behind the same subscription gate. No content is held. */
    @Synchronized fun detail(session: String?, seq: Long): JSONObject {
        purge()
        val s = session?.takeIf { it.isNotBlank() }?.let { sessions[it] } ?: return refusal(SUBSCRIPTION_REQUIRED, REMEDY)
        val event = s.ring.firstOrNull { it.seq == seq } ?: return refusal("not_found", "No retained event with seq $seq in this session's ring buffer.")
        return JSONObject().put("ok", true).put("readOnly", true).put("event", event.toJson())
            .put("contentIncluded", false)
            .put("note", "Event facts only: this gate never receives or stores a notification's title or text.")
    }

    /** Drops every subscription and buffer (memory only). */
    @Synchronized fun reset() { sessions.clear() }

    /** Drops one session's subscription and buffer. */
    @Synchronized fun unsubscribe(session: String?) { if (!session.isNullOrBlank()) sessions.remove(session) }

    private fun purge() {
        val now = clock()
        sessions.entries.removeAll { now >= it.value.expiresAt }
    }

    private fun evictOldest() {
        sessions.entries.minByOrNull { it.value.expiresAt }?.let { sessions.remove(it.key) }
    }

    private fun refusal(error: String, note: String): JSONObject = JSONObject().put("ok", false).put("error", error).put("note", note)

    companion object {
        const val EVENT_NAME = "notification_arrived"
        const val SUBSCRIPTION_REQUIRED = "subscription_required"
        const val DEFAULT_CAPACITY = 100
        const val DEFAULT_LIMIT = 20
        /** A subscription lasts 30 minutes after its last registration (renew by subscribing again). */
        const val SUBSCRIPTION_TTL_MS = 30L * 60_000
        const val MAX_RULES = 32
        private const val MAX_SESSIONS = 1024
        private val RULE_ID = Regex("[A-Za-z0-9._-]{1,64}")
        private val PACKAGE = Regex("[A-Za-z0-9_]{1,100}(\\.[A-Za-z0-9_]{1,100})*")
        private const val REMEDY = "This notification event read was refused: no active subscription for this session. Register one at on-load " +
            "(notifications_subscribe) with the verified MCP session id and its allowed package rules first; a subscription expires unless renewed " +
            "(after ${SUBSCRIPTION_TTL_MS / 60_000} minutes unless a longer time was given)."

        /** The one gate of the process; the notification listener hook records into it. */
        val shared: NotificationEventGate by lazy { NotificationEventGate() }

        /** Listener hook: reports ONLY the package name a notification came from — never its title or text. */
        fun record(packageName: String): List<JSONObject> = shared.record(packageName)
    }
}
