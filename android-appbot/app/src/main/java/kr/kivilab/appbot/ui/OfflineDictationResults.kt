package kr.kivilab.appbot.ui

import java.util.UUID

/**
 * Result boundary for one explicitly authorized, on-device capture session. It neither opens a
 * microphone nor grants permission. The lifecycle owner calls stop/close synchronously before
 * allowing another route; the offline decoder only receives the current opaque Utterance.
 *
 * Call all mutations on a dedicated worker: submitFinal() can write the app-private database. The
 * lock serializes writes with revocation so no pending result can write after close returns.
 */
internal class OfflineDictationResults(
    private val sink: Sink,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    class Session internal constructor() {
        private val revoked = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun revoke() { revoked.set(true) }
        internal fun isAuthorized() = !revoked.get()
    }
    class Route internal constructor(private val session: Session) {
        private val revoked = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun revoke() { revoked.set(true) }
        internal fun isAuthorized() = !revoked.get() && session.isAuthorized()
    }
    class Utterance internal constructor()

    enum class Evidence {
        /** An explicitly confirmed audio-backed final that is safe to offer in the IME. */
        CONFIRMED_CAPTION,
        /** An audio-backed final that is still too uncertain for IME insertion. */
        CONFIRMED_REVIEW,
        /** Inferred, predicted, unsupported or otherwise not audio-confirmed. */
        UNVERIFIED,
    }

    enum class Write { INSERTED, ALREADY_EXISTS, TEMPORARILY_UNAVAILABLE }
    enum class Outcome { ARCHIVED, REJECTED, RETRY_REQUIRED }
    /** What a filler-only final became: joined into the previous filler line, its own filler line, or neither. */
    enum class FillerOutcome { MERGED, INSERTED, REJECTED, RETRY_REQUIRED }
    /** The sink's answer to a filler-only final; [merged] true when it joined the previous filler line. */
    data class FillerWrite(val write: Write, val merged: Boolean = false)

    fun interface Sink {
        fun appendFinal(sessionId: String, sequence: Long, spokenAt: Long, text: String, imeEligible: Boolean): Write
        /** A filler-only word ("음"): joined into the previous filler line when the sink allows it, else its own line. */
        fun appendFiller(sessionId: String, sequence: Long, spokenAt: Long, filler: String, imeEligible: Boolean): FillerWrite =
            FillerWrite(appendFinal(sessionId, sequence, spokenAt, filler, imeEligible))
    }

    private data class ActiveSession(val key: Session, val storageId: String, var next: Long = 0)
    private data class ActiveRoute(val key: Route, val epoch: Long)
    private data class ActiveUtterance(
        val key: Utterance, val sequence: Long, val spokenAt: Long, var lastUpdate: Long = -1,
    )

    private val preview = LocalCaptionPreview()
    private var session: ActiveSession? = null
    private var route: ActiveRoute? = null
    private var utterance: ActiveUtterance? = null
    /** Ended sentences awaiting their decode; each keeps its sequence and time. Bounded by the caller's queue. */
    private val deferred = HashMap<Utterance, ActiveUtterance>()
    private var routeEpoch = -1L

    /** Called only by the authorization owner after explicit session-start consent. */
    @Synchronized fun startAuthorizedSession(): Session? {
        if (session != null) return null
        return Session().also { session = ActiveSession(it, UUID.randomUUID().toString()) }
    }

    /** Called only after the lifecycle owner has established the current permitted audio route. */
    @Synchronized fun openRoute(key: Session): Route? {
        if (session?.key !== key || !key.isAuthorized() || routeEpoch == Long.MAX_VALUE) return null
        clearRoute()
        routeEpoch++
        check(preview.start(routeEpoch))
        return Route(key).also { route = ActiveRoute(it, routeEpoch) }
    }

    /** Mute, lost permission, focus policy, and route discontinuity invalidate old decoder handles. */
    @Synchronized fun closeRoute(key: Route): Boolean {
        if (route?.key !== key) return false
        clearRoute()
        return true
    }

    @Synchronized fun stop(key: Session): Boolean {
        if (session?.key !== key) return false
        key.revoke()
        clearRoute()
        session = null
        return true
    }

    @Synchronized fun beginUtterance(key: Route, observedAtMillis: Long? = null): Utterance? {
        if (route?.key !== key || !key.isAuthorized() || utterance != null || session?.key?.isAuthorized() != true) return null
        val active = session ?: return null
        val at = observedAtMillis ?: nowMillis()
        if (at < 0 || active.next == Long.MAX_VALUE) return null
        return Utterance().also { utterance = ActiveUtterance(it, active.next++, at) }
    }

    @Synchronized fun partial(key: Utterance, decoderStep: Long, hypothesis: String, audioBacked: Boolean,
        words: List<LiveWord> = emptyList()): Boolean {
        val state = utterance ?: return false
        val current = route ?: return false
        if (!current.key.isAuthorized() || session?.key?.isAuthorized() != true || state.key !== key || decoderStep <= state.lastUpdate || !audioBacked) return false
        state.lastUpdate = decoderStep
        // Invalid, blank or overlarge preview breaks prefix agreement without archiving any text.
        return preview.update(current.epoch, decoderStep, hypothesis, words) != null
    }

    /** The sentence ended but its text is not decoded yet: the next sentence may begin. */
    @Synchronized fun defer(key: Utterance): Boolean {
        val state = utterance?.takeIf { it.key === key } ?: return false
        deferred[key] = state
        endUtterance()
        return true
    }

    private fun find(key: Utterance) = deferred[key] ?: utterance?.takeIf { it.key === key }

    private fun finish(key: Utterance) { if (deferred.remove(key) == null) endUtterance() }

    /** Pull on render. A closed or replaced route cannot retrieve the current session's preview. */
    @Synchronized fun currentPreview(key: Route): LocalCaptionPreview.View? =
        if (route?.key === key && key.isAuthorized()) preview.current() else null

    /** Only for the optional review-only canary, while the exact original utterance is current.
     * A caller must admit PCM only after ARCHIVED, never on rejected/duplicate writes. */
    @Synchronized fun retryIdentity(key: Utterance): DeferredRecognitionQueue.Key? {
        val state = find(key) ?: return null
        val active = session ?: return null
        if (!active.key.isAuthorized() || route?.key?.isAuthorized() != true) return null
        return DeferredRecognitionQueue.Key(active.storageId, state.sequence, state.spokenAt)
    }

    @Synchronized fun discard(key: Utterance): Boolean {
        if (deferred.remove(key) != null) return true
        if (utterance?.key !== key) return false
        endUtterance()
        return true
    }

    @Synchronized fun submitFinal(key: Utterance, decoderStep: Long, text: String, evidence: Evidence): Outcome {
        val state = find(key) ?: return Outcome.REJECTED
        val active = session ?: return Outcome.REJECTED
        if (!active.key.isAuthorized() || route?.key?.isAuthorized() != true || decoderStep <= state.lastUpdate ||
            evidence == Evidence.UNVERIFIED || !validFinalText(text)) return Outcome.REJECTED

        // This authorization read is the archive admission linearization point.
        // Stop never waits on a sink already admitted under the old authorization.
        if (!active.key.isAuthorized() || route?.key?.isAuthorized() != true) return Outcome.REJECTED
        val result = sink.appendFinal(active.storageId, state.sequence, state.spokenAt, text,
            evidence == Evidence.CONFIRMED_CAPTION)
        return when (result) {
            Write.INSERTED -> { finish(key); Outcome.ARCHIVED }
            Write.ALREADY_EXISTS -> { finish(key); Outcome.REJECTED }
            // Do not hold final text in the adapter; caller may resubmit exactly while route is active.
            Write.TEMPORARILY_UNAVAILABLE -> Outcome.RETRY_REQUIRED
        }
    }

    /** A filler-only single word (already normalized by [DictationFillerFilter]): same admission and linearization as [submitFinal]. */
    @Synchronized fun submitFiller(key: Utterance, decoderStep: Long, filler: String, evidence: Evidence): FillerOutcome {
        val state = find(key) ?: return FillerOutcome.REJECTED
        val active = session ?: return FillerOutcome.REJECTED
        if (!active.key.isAuthorized() || route?.key?.isAuthorized() != true || decoderStep <= state.lastUpdate ||
            evidence == Evidence.UNVERIFIED || !validFinalText(filler)) return FillerOutcome.REJECTED
        if (!active.key.isAuthorized() || route?.key?.isAuthorized() != true) return FillerOutcome.REJECTED
        val result = sink.appendFiller(active.storageId, state.sequence, state.spokenAt, filler,
            evidence == Evidence.CONFIRMED_CAPTION)
        return when (result.write) {
            Write.INSERTED -> { finish(key); if (result.merged) FillerOutcome.MERGED else FillerOutcome.INSERTED }
            Write.ALREADY_EXISTS -> { finish(key); FillerOutcome.REJECTED }
            Write.TEMPORARILY_UNAVAILABLE -> FillerOutcome.RETRY_REQUIRED
        }
    }

    private fun validFinalText(value: String): Boolean {
        if (value.length !in 1..4000) return false
        var hasContent = false
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) return false
                hasContent = true
                i += 2
                continue
            }
            if (ch.isLowSurrogate() || (ch.isISOControl() && ch != '\n' && ch != '\t')) return false
            if (!ch.isWhitespace() && !Character.isSpaceChar(ch)) hasContent = true
            i++
        }
        return hasContent
    }

    private fun endUtterance() {
        route?.let { preview.resetUtterance(it.epoch) }
        utterance = null
    }

    private fun clearRoute() {
        route?.let { it.key.revoke(); preview.clear(it.epoch) }
        route = null
        utterance = null
        deferred.clear()
    }
}
