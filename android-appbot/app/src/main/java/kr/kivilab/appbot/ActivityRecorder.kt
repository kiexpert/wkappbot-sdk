package kr.kivilab.appbot

/**
 * Process-local "recently used" seats for the home activity feed: one per feature family and one
 * per AI session, grouped by (authenticated pairing scope, client, session id). A session id is
 * the AI app's own session id when it sends one (`claudeSessionId`), else the hashed MCP session
 * number -- so one AI conversation that reconnects under a new MCP session number still stays one
 * card, while different clients, different pairings or different sessions stay separate. Bounded
 * and memory-only: a sanitized label, a state word, a tool count, the last tool label, a few
 * recent call notes, the owner-notice mailbox address and its binding, and a time -- never tool
 * arguments, page text, a token or a mail body.
 *
 * A connection that only initialized (no tool call yet) is remembered for its label/address but
 * is not a card: orphan/empty sessions never crowd the feed, and are dropped after [ORPHAN_MS].
 *
 * The owner-notice address follows the newest authenticated connection generation only: a
 * reconnect's initialized generation replaces the previous address (or clears it when that newer
 * connection has no verified mailbox seat), and a slower call started under an older generation
 * that finishes later never writes its address back. [noticeTarget] is the one place the UI reads
 * the current address from.
 *
 * A call is counted twice: [beginToolCall] when it starts (in-flight count + 1, returns a one-shot
 * [Call] handle) and [Call.end] when it ends, in a finally also when it threw (in-flight count - 1).
 * The in-flight count -- not the time since the last call -- is what makes a card read 실행 중, so a
 * three-minute call shows 실행 중 while it runs and stops showing it the moment it ends.
 */
internal object ActivityRecorder {
    const val MAX_FEATURES = 16
    const val MAX_SESSIONS = 64
    /** A tool call that ended this recently leaves the card reading 방금 사용 (no longer 실행 중). */
    const val RECENT_MS = 60_000L
    /** Seats not used for a day drop off the cards. */
    const val STALE_MS = 24L * 3600_000
    /** An initialize-only seat with no tool call is forgotten after this (never a card, never stays in the map). */
    const val ORPHAN_MS = 10L * 60_000
    const val MAX_RECENT_CALLS = 5

    const val STATE_QUEUED = "queued"
    const val STATE_RUNNING = "running"
    const val STATE_RECENT = "recent"
    const val STATE_IDLE = "idle"
    const val STATE_OK = "완료"
    const val STATE_ERROR = "오류"
    /** Feature seat word while one of its calls is in flight; the card shows it verbatim. */
    const val STATE_IN_FLIGHT = "실행 중"

    private class FeatureSeat(val feature: String, var label: String, var state: String, var lastUsedAt: Long) {
        var inFlight = 0
    }
    private class SessionSeat(val scope: String, val client: String, val sessionId: String, var label: String, var tools: Int, var lastUsedAt: Long) {
        var inFlight = 0
        var lastTool: String = ""
        var notifyId: String? = null
        var notifyOwner: String? = null
        var notifySession: String? = null
        /** Generation of the authenticated connection that owns [notifyId]; older generations never overwrite it. */
        var addressGeneration: Long = Long.MIN_VALUE
        val recent = ArrayDeque<ActivityCardCore.CallNote>()
        val key: String get() = ActivityCardCore.sessionKey(scope, client, sessionId)
    }

    private val features = object : LinkedHashMap<String, FeatureSeat>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FeatureSeat>?): Boolean = size > MAX_FEATURES
    }
    private val sessions = object : LinkedHashMap<String, SessionSeat>(16, 0.75f, true) {}

    /**
     * A verified MCP session was initialized. It is remembered so that the first tool call finds
     * its label and owner-notice address, but a connection with no tool call is never a card (the
     * orphan/empty sessions are filtered out of [sessions]). Calling it again for an existing
     * (scope, client, session id) seat -- an app reconnect -- refreshes label and the address of
     * the newest generation only; it never resets the tool count or moves the card's activity time.
     */
    @Synchronized fun noteSession(scope: String?, client: String?, sessionId: String?, label: String?,
                                  notifyId: String? = null, notifyOwner: String? = null, notifySession: String? = null,
                                  generation: Long = 1L, at: Long = System.currentTimeMillis()) {
        val id = cleanId(sessionId) ?: return
        // Internal identifiers (scope hash, client slug, session id) stay whole and unmodified; only
        // the display label goes through the 40-char display sanitizer. The card key encodes them
        // losslessly (percent-encoding), so two distinct opaque ids never collide through sanitize().
        val sc = cleanScope(scope)
        val c = cleanClient(client, label)
        val clean = ActivityCardCore.sanitize(label)
        val key = ActivityCardCore.sessionKey(sc, c, id)
        val seat = sessions.getOrPut(key) { SessionSeat(sc, c, id, clean, 0, at) }
        if (clean.isNotEmpty()) seat.label = clean
        applyAddress(seat, generation, notifyId, notifyOwner, notifySession)
        trimSessions()
    }

    /**
     * A tool call started for the session (scope, client, sessionId) (either may be null when the
     * call carried no verified session): the session seat and, when the tool belongs to a feature,
     * that feature's seat get +1 in flight, so their cards read 실행 중 while the call runs. Only
     * the feature family key ([ActivityCardCore.featureOf]) and a short tool label leave here --
     * never the call's arguments or result. Returns the [Call] handle whose [Call.end] lowers the
     * count exactly once.
     */
    @Synchronized fun beginToolCall(scope: String?, client: String?, sessionId: String?, label: String?,
                                    tool: String, argv: List<String> = emptyList(),
                                    notifyId: String? = null, notifyOwner: String? = null, notifySession: String? = null,
                                    generation: Long = 1L, at: Long = System.currentTimeMillis()): Call {
        val id = cleanId(sessionId)
        val sc = cleanScope(scope)
        val c = cleanClient(client, label)
        val clean = ActivityCardCore.sanitize(label)
        val toolLabel = ActivityCardCore.toolLabel(tool, argv)
        if (id != null) {
            val key = ActivityCardCore.sessionKey(sc, c, id)
            val seat = sessions.getOrPut(key) { SessionSeat(sc, c, id, clean, 0, at) }
            if (clean.isNotEmpty()) seat.label = clean
            applyAddress(seat, generation, notifyId, notifyOwner, notifySession)
            seat.inFlight += 1
            seat.lastUsedAt = at
            seat.lastTool = toolLabel
            trimSessions()
        }
        val feature = ActivityCardCore.featureOf(tool, argv)
        if (feature != null) {
            val seat = features[feature] ?: FeatureSeat(feature, ActivityCardCore.featureLabel(feature), STATE_OK, at).also { features[feature] = it }
            seat.inFlight += 1
            seat.lastUsedAt = at
        }
        return Call(sc, c, id, clean, toolLabel, feature)
    }

    /**
     * One started call. [end] lowers the in-flight count at most once -- a second [end] is a no-op
     * (AtomicBoolean), so a double finish can never take another in-flight call's count down.
     * [ok] false (an error answer, or a call that threw) marks the feature seat 오류 and the call
     * note 오류. It never writes the owner-notice address: a slower call of an older connection
     * that ends after a reconnect cannot overwrite the newer connection's address.
     */
    class Call internal constructor(
        private val scope: String,
        private val client: String,
        private val sessionId: String?,
        private val label: String,
        private val toolLabel: String,
        private val feature: String?,
    ) {
        private val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun end(ok: Boolean = true, at: Long = System.currentTimeMillis()) {
            if (finished.compareAndSet(false, true)) finish(scope, client, sessionId, label, toolLabel, feature, ok, at)
        }
    }

    /**
     * The call that [beginToolCall] started has ended -- also when it threw ([ok] false): the
     * in-flight count goes back down (never below zero), the session's tool count goes up (a failed
     * first call still counts, so the seat moves past 대기), the recent-call note is added (bounded)
     * and the feature seat takes 완료/오류. Every begun call is ended in a finally, and [Call.end]
     * is one-shot, so the count cannot stay raised after the call is over.
     */
    @Synchronized private fun finish(scope: String, client: String, sessionId: String?, label: String, toolLabel: String,
                                     feature: String?, ok: Boolean, at: Long) {
        if (sessionId != null) {
            val key = ActivityCardCore.sessionKey(scope, client, sessionId)
            val seat = sessions.getOrPut(key) { SessionSeat(scope, client, sessionId, label, 0, at) }
            if (seat.inFlight > 0) seat.inFlight -= 1
            seat.tools += 1
            seat.lastUsedAt = at
            seat.lastTool = toolLabel
            seat.recent.addLast(ActivityCardCore.CallNote(toolLabel, ok, at))
            while (seat.recent.size > MAX_RECENT_CALLS) seat.recent.removeFirst()
            trimSessions()
        }
        if (feature != null) {
            val seat = features.getOrPut(feature) { FeatureSeat(feature, ActivityCardCore.featureLabel(feature), STATE_OK, at) }
            if (seat.inFlight > 0) seat.inFlight -= 1
            seat.state = if (ok) STATE_OK else STATE_ERROR
            seat.lastUsedAt = at
        }
    }

    /**
     * The address binding follows only the newest authenticated connection generation. A newer
     * generation replaces it -- including clearing it when that newer connection has no verified
     * mailbox seat (fail-closed, never keep an older address); an older generation's call is ignored.
     * A non-positive generation (unknown/evicted/expired session number) never writes an address.
     */
    private fun applyAddress(seat: SessionSeat, generation: Long, notifyId: String?, notifyOwner: String?, notifySession: String?) {
        if (generation <= 0L || generation < seat.addressGeneration) return
        seat.addressGeneration = generation
        seat.notifyId = notifyId?.takeIf { it.isNotBlank() }
        seat.notifyOwner = if (seat.notifyId == null) null else notifyOwner?.takeIf { it.isNotBlank() }
        seat.notifySession = if (seat.notifyId == null) null else notifySession?.takeIf { it.isNotBlank() }
    }

    /**
     * The current owner-notice target of the session card [key], read atomically by the
     * intervention screen at send time (never a snapshot taken when the screen opened). Null when
     * the seat is gone or its newest connection has no verified mailbox address.
     */
    @Synchronized fun noticeTarget(key: String): ActivityNotice.Target? {
        val seat = sessions[key] ?: return null
        val id = seat.notifyId ?: return null
        val owner = seat.notifyOwner ?: return null
        val session = seat.notifySession ?: return null
        return ActivityNotice.Target(id, owner, session)
    }

    @Synchronized fun features(now: Long = System.currentTimeMillis()): List<ActivityCardCore.Feature> =
        features.values.filter { now - it.lastUsedAt <= STALE_MS }.map {
            ActivityCardCore.Feature(it.feature, it.label, if (it.inFlight > 0) STATE_IN_FLIGHT else it.state, it.lastUsedAt)
        }

    /**
     * The session cards: seats that have run at least one call (or have one in flight now) and
     * were used within a day. Initialize-only orphan seats never appear.
     */
    @Synchronized fun sessions(now: Long = System.currentTimeMillis()): List<ActivityCardCore.Session> {
        sessions.entries.removeAll { (_, seat) ->
            seat.inFlight == 0 && seat.tools == 0 && now - seat.lastUsedAt > ORPHAN_MS
        }
        return sessions.values
            .filter { now - it.lastUsedAt <= STALE_MS && (it.tools > 0 || it.inFlight > 0) }
            .map {
                val state = when {
                    it.inFlight > 0 -> STATE_RUNNING
                    it.tools == 0 -> STATE_QUEUED
                    now - it.lastUsedAt <= RECENT_MS -> STATE_RECENT
                    else -> STATE_IDLE
                }
                ActivityCardCore.Session(it.scope, it.client, it.sessionId, it.label, state, it.tools, it.lastUsedAt,
                    it.lastTool, it.recent.toList(), it.notifyId, it.notifyOwner, it.notifySession)
            }
    }

    /** Tests only: forget every seat. */
    @Synchronized fun reset() {
        features.clear()
        sessions.clear()
    }

    /** Bounded map: drop the oldest initialize-only seat first, else the oldest idle seat, never an in-flight one if avoidable. */
    private fun trimSessions() {
        while (sessions.size > MAX_SESSIONS) {
            val victim = sessions.entries.firstOrNull { it.value.inFlight == 0 && it.value.tools == 0 }
                ?: sessions.entries.firstOrNull { it.value.inFlight == 0 }
                ?: sessions.entries.firstOrNull()
                ?: return
            sessions.remove(victim.key)
        }
    }

    /** Internal client slug for grouping: raw and whole (never the 40-char display sanitizer). */
    private fun cleanClient(raw: String?, label: String?): String =
        slug(raw) ?: slug(label) ?: "unknown"

    /** A grouping slug keeps only identifier characters, so a free-form display label can never put text or a secret into a key. */
    private fun slug(raw: String?): String? {
        val s = opaque(raw)?.take(80) ?: return null
        return s.takeIf { it.all { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' } }
    }

    /** Internal pairing scope (full SHA-256 hex) for grouping: raw and whole. */
    private fun cleanScope(raw: String?): String = opaque(raw) ?: ""

    /** Internal session id for grouping: raw and whole, no display sanitizing or truncation. */
    private fun cleanId(raw: String?): String? = opaque(raw)

    private fun opaque(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) }
}
