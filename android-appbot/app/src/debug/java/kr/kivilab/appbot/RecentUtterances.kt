package kr.kivilab.appbot

/** Private, local text storage supplied by the Android host; no audio or interim data is accepted. */
internal interface FinalTranscriptStore {
    data class Session(val id: Long, val startedAtEpochMillis: Long)

    data class Final(
        val session: Session,
        val sequence: Long,
        val finalizedAtEpochMillis: Long,
        val text: String,
    ) {
        override fun toString() = "Final(session=${session.id}, sequence=$sequence, text=<redacted>)"
    }

    /** Allocate a new persisted session ID, unique across stop, restart, and owner deletion. */
    fun beginSession(startedAtEpochMillis: Long): Session

    /**
     * Save every final locally, with unique (session ID, sequence); no trimming to the display cap.
     * A durable implementation must return true only after the write is durable, false for duplicates,
     * and report storage failures rather than pretending to have saved the text.
     */
    fun append(final: Final): Boolean

    /** Newest first by persisted append order, even if wall-clock time changes. A non-destructive query. */
    fun recentFinals(limit: Int): List<Final>

    /** Explicit owner-only deletion entry points. Deletion does not recycle session IDs. */
    fun deleteSession(sessionId: Long)
    fun deleteAll()
}

/**
 * Presentation controller for a future explicitly started transcription session.
 * No microphone, audio, network, file, backup, or log APIs. Final text goes only to the injected
 * local store. Neither the volatile interim nor a fixed-size history is written by this controller.
 */
internal class RecentUtterances(
    private val store: FinalTranscriptStore,
    private val epochMillis: () -> Long = System::currentTimeMillis,
) {
    /** Opaque callback owner. A stale callback cannot modify a later session. */
    class Session internal constructor(internal val record: FinalTranscriptStore.Session)

    data class Interim(val sequence: Long, val text: String) {
        override fun toString() = "Interim(sequence=$sequence, text=<redacted>)"
    }

    data class Snapshot(
        val active: Boolean,
        /** At most nine newest finalized utterances; this is not the retained history. */
        val finalized: List<FinalTranscriptStore.Final>,
        /** Latest in-progress utterance, separate from the nine final slots. */
        val interim: Interim?,
    )

    private var session: Session? = null
    private var interim: Interim? = null
    private var maxFinalSequence: Long? = null

    @Synchronized
    fun start(): Session {
        val owner = Session(store.beginSession(epochMillis()))
        session = owner
        clearVolatile()
        return owner
    }

    /** Stop discards interim and invalidates callbacks; final text remains in the local store. */
    @Synchronized
    fun stop(owner: Session): Boolean {
        if (session !== owner) return false
        session = null
        clearVolatile()
        return true
    }

    @Synchronized
    fun updateInterim(owner: Session, sequence: Long, text: String): Boolean {
        if (!acceptsInterim(owner, sequence) || (interim?.sequence?.let { sequence < it } == true)) return false
        val clean = text.trim()
        if (clean.isEmpty()) {
            if (interim?.sequence != sequence) return false
            interim = null
        } else {
            interim = Interim(sequence, clean)
        }
        return true
    }

    /** Save a finalized segment with a stable session-local sequence, even if callbacks arrive out of order. */
    @Synchronized
    fun appendFinal(owner: Session, sequence: Long, text: String): Boolean {
        if (session !== owner || sequence < 0) return false
        val clean = text.trim()
        if (clean.isEmpty() ||
            !store.append(FinalTranscriptStore.Final(owner.record, sequence, epochMillis(), clean))
        ) return false
        maxFinalSequence = maxOf(maxFinalSequence ?: sequence, sequence)
        if (interim?.sequence?.let { it <= sequence } == true) interim = null
        return true
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(session != null, store.recentFinals(DISPLAY_LIMIT).take(DISPLAY_LIMIT).toList(), interim)

    /** Invoke only on an explicit owner deletion, never as part of stop or restart. */
    @Synchronized
    fun deleteSession(sessionId: Long) {
        store.deleteSession(sessionId)
        if (session?.record?.id == sessionId) {
            session = null
            clearVolatile()
        }
    }

    /** Invoke only on an explicit owner deletion. Delayed callbacks cannot recreate deleted text. */
    @Synchronized
    fun deleteAll() {
        store.deleteAll()
        session = null
        clearVolatile()
    }

    private fun acceptsInterim(owner: Session, sequence: Long): Boolean =
        session === owner && sequence >= 0 && (maxFinalSequence?.let { sequence > it } ?: true)

    private fun clearVolatile() {
        interim = null
        maxFinalSequence = null
    }

    private companion object {
        const val DISPLAY_LIMIT = 9
    }
}
