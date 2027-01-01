package kr.kivilab.appbot

/**
 * Process-local "recently used" seats for the home activity cards: one per feature and one per
 * AI session (the journal id seat key the mailbox already uses for ai_recv/ai_send/ai_ack).
 * Bounded and memory-only: a sanitized label, a state word, a tool count and a wall-clock time
 * -- never tool arguments, page text, a token or a mail body.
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
    private class SessionSeat(val journalId: String, var label: String, var tools: Int, var lastUsedAt: Long) {
        var inFlight = 0
    }

    private val features = object : LinkedHashMap<String, FeatureSeat>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FeatureSeat>?): Boolean = size > MAX_FEATURES
    }
    private val sessions = object : LinkedHashMap<String, SessionSeat>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SessionSeat>?): Boolean = size > MAX_SESSIONS
    }

    /** A verified MCP session was initialized: its seat card exists (queued) until its first tool call. */
    @Synchronized fun noteSession(journalId: String, client: String?, at: Long = System.currentTimeMillis()) {
        val id = key(journalId) ?: return
        val label = ActivityCardCore.sanitize(client)
        val seat = sessions[id]
        if (seat == null) sessions[id] = SessionSeat(id, label, 0, at)
        else {
            if (label.isNotEmpty()) seat.label = label
            if (seat.tools == 0 && seat.inFlight == 0) seat.lastUsedAt = at
        }
    }

    /**
     * A tool call started for the session [journalId] (null when the call carried no verified
     * session): the session seat and, when the tool belongs to a feature, that feature's seat get
     * +1 in flight, so their cards read 실행 중 while the call runs. Only the feature family key
     * ([ActivityCardCore.featureOf]) leaves here -- never the call's arguments or result.
     * Returns the [Call] handle whose [Call.end] lowers the count exactly once.
     */
    @Synchronized fun beginToolCall(journalId: String?, client: String?, tool: String, argv: List<String> = emptyList(),
                                    at: Long = System.currentTimeMillis()): Call {
        val id = journalId?.let(::key)
        val label = ActivityCardCore.sanitize(client)
        if (id != null) {
            val seat = sessions[id] ?: SessionSeat(id, label, 0, at).also { sessions[id] = it }
            if (label.isNotEmpty()) seat.label = label
            seat.inFlight += 1
            seat.lastUsedAt = at
        }
        val feature = ActivityCardCore.featureOf(tool, argv)
        if (feature != null) {
            val seat = features[feature] ?: FeatureSeat(feature, ActivityCardCore.featureLabel(feature), STATE_OK, at).also { features[feature] = it }
            seat.inFlight += 1
            seat.lastUsedAt = at
        }
        return Call(id, label, tool, argv)
    }

    /**
     * One started call. [end] lowers the in-flight count at most once -- a second [end] is a no-op
     * (AtomicBoolean), so a double finish can never take another in-flight call's count down.
     * [ok] false (an error answer, or a call that threw) marks the feature seat 오류.
     */
    class Call internal constructor(
        private val journalId: String?,
        private val client: String?,
        private val tool: String,
        private val argv: List<String>,
    ) {
        private val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun end(ok: Boolean = true, at: Long = System.currentTimeMillis()) {
            if (finished.compareAndSet(false, true)) finish(journalId, client, tool, argv, ok, at)
        }
    }

    /**
     * The call that [beginToolCall] started has ended -- also when it threw ([ok] false): the
     * in-flight count goes back down (never below zero), the session's tool count goes up (a failed
     * first call still counts, so the seat moves past 대기) and the feature seat takes 완료/오류.
     * Every begun call is ended in a finally, and [Call.end] is one-shot, so the count cannot stay
     * raised after the call is over.
     */
    @Synchronized private fun finish(journalId: String?, client: String?, tool: String, argv: List<String>, ok: Boolean, at: Long) {
        if (journalId != null) {
            val seat = sessions[journalId] ?: SessionSeat(journalId, client.orEmpty(), 0, at).also { sessions[journalId] = it }
            if (seat.inFlight > 0) seat.inFlight -= 1
            seat.tools += 1
            seat.lastUsedAt = at
        }
        val feature = ActivityCardCore.featureOf(tool, argv) ?: return
        val seat = features[feature] ?: FeatureSeat(feature, ActivityCardCore.featureLabel(feature), STATE_OK, at).also { features[feature] = it }
        if (seat.inFlight > 0) seat.inFlight -= 1
        seat.state = if (ok) STATE_OK else STATE_ERROR
        seat.lastUsedAt = at
    }

    @Synchronized fun features(now: Long = System.currentTimeMillis()): List<ActivityCardCore.Feature> =
        features.values.filter { now - it.lastUsedAt <= STALE_MS }.map {
            ActivityCardCore.Feature(it.feature, it.label, if (it.inFlight > 0) STATE_IN_FLIGHT else it.state, it.lastUsedAt)
        }

    @Synchronized fun sessions(now: Long = System.currentTimeMillis()): List<ActivityCardCore.Session> =
        sessions.values.filter { now - it.lastUsedAt <= STALE_MS }.map {
            val state = when {
                it.inFlight > 0 -> STATE_RUNNING
                it.tools == 0 -> STATE_QUEUED
                now - it.lastUsedAt <= RECENT_MS -> STATE_RECENT
                else -> STATE_IDLE
            }
            ActivityCardCore.Session(it.journalId, it.label, state, it.tools, it.lastUsedAt)
        }

    /** Tests only: forget every seat. */
    @Synchronized fun reset() {
        features.clear()
        sessions.clear()
    }

    private fun key(raw: String): String? {
        val id = raw.trim()
        return id.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }
    }
}
