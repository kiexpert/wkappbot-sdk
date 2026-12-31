package kr.kivilab.appbot

/**
 * Process-local "recently used" seats for the home activity cards: one per feature and one per
 * AI session (the journal id seat key the mailbox already uses for ai_recv/ai_send/ai_ack).
 * Bounded and memory-only: a sanitized label, a state word, a tool count and a wall-clock time
 * -- never tool arguments, page text, a token or a mail body.
 */
internal object ActivityRecorder {
    const val MAX_FEATURES = 16
    const val MAX_SESSIONS = 64
    /** A session whose last tool call is this recent reads as running on its card. */
    const val RUNNING_MS = 60_000L
    /** Seats not used for a day drop off the cards. */
    const val STALE_MS = 24L * 3600_000

    const val STATE_QUEUED = "queued"
    const val STATE_RUNNING = "running"
    const val STATE_IDLE = "idle"
    const val STATE_OK = "완료"
    const val STATE_ERROR = "오류"

    private class FeatureSeat(val feature: String, var label: String, var state: String, var lastUsedAt: Long)
    private class SessionSeat(val journalId: String, var label: String, var tools: Int, var lastUsedAt: Long)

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
            if (seat.tools == 0) seat.lastUsedAt = at
        }
    }

    /**
     * One tool call of the session [journalId] (null when the call carried no verified session):
     * updates the session seat and, when the tool belongs to a feature, that feature's seat.
     * [ok] is false when the tool answered with an error.
     */
    @Synchronized fun noteToolCall(journalId: String?, client: String?, tool: String, argv: List<String> = emptyList(),
                                   ok: Boolean = true, at: Long = System.currentTimeMillis()) {
        val id = journalId?.let(::key)
        if (id != null) {
            val label = ActivityCardCore.sanitize(client)
            val seat = sessions[id] ?: SessionSeat(id, label, 0, at).also { sessions[id] = it }
            if (label.isNotEmpty()) seat.label = label
            seat.tools += 1
            seat.lastUsedAt = at
        }
        val feature = ActivityCardCore.featureOf(tool, argv) ?: return
        val seat = features[feature] ?: FeatureSeat(feature, ActivityCardCore.featureLabel(feature), STATE_OK, at).also { features[feature] = it }
        seat.state = if (ok) STATE_OK else STATE_ERROR
        seat.lastUsedAt = at
    }

    @Synchronized fun features(now: Long = System.currentTimeMillis()): List<ActivityCardCore.Feature> =
        features.values.filter { now - it.lastUsedAt <= STALE_MS }.map { ActivityCardCore.Feature(it.feature, it.label, it.state, it.lastUsedAt) }

    @Synchronized fun sessions(now: Long = System.currentTimeMillis()): List<ActivityCardCore.Session> =
        sessions.values.filter { now - it.lastUsedAt <= STALE_MS }.map {
            val state = when {
                it.tools == 0 -> STATE_QUEUED
                now - it.lastUsedAt <= RUNNING_MS -> STATE_RUNNING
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
