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
    class Session internal constructor()
    class Route internal constructor()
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

    fun interface Sink {
        fun appendFinal(sessionId: String, sequence: Long, spokenAt: Long, text: String, imeEligible: Boolean): Write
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
    private var routeEpoch = -1L

    /** Called only by the authorization owner after explicit session-start consent. */
    @Synchronized fun startAuthorizedSession(): Session? {
        if (session != null) return null
        return Session().also { session = ActiveSession(it, UUID.randomUUID().toString()) }
    }

    /** Called only after the lifecycle owner has established the current permitted audio route. */
    @Synchronized fun openRoute(key: Session): Route? {
        if (session?.key !== key || routeEpoch == Long.MAX_VALUE) return null
        clearRoute()
        routeEpoch++
        check(preview.start(routeEpoch))
        return Route().also { route = ActiveRoute(it, routeEpoch) }
    }

    /** Mute, lost permission, focus policy, and route discontinuity invalidate old decoder handles. */
    @Synchronized fun closeRoute(key: Route): Boolean {
        if (route?.key !== key) return false
        clearRoute()
        return true
    }

    @Synchronized fun stop(key: Session): Boolean {
        if (session?.key !== key) return false
        clearRoute()
        session = null
        return true
    }

    @Synchronized fun beginUtterance(key: Route): Utterance? {
        if (route?.key !== key || utterance != null) return null
        val active = session ?: return null
        val at = nowMillis()
        if (at < 0 || active.next == Long.MAX_VALUE) return null
        return Utterance().also { utterance = ActiveUtterance(it, active.next++, at) }
    }

    @Synchronized fun partial(key: Utterance, decoderStep: Long, hypothesis: String, audioBacked: Boolean): Boolean {
        val state = utterance ?: return false
        val current = route ?: return false
        if (state.key !== key || decoderStep <= state.lastUpdate || !audioBacked) return false
        state.lastUpdate = decoderStep
        // Invalid, blank or overlarge preview breaks prefix agreement without archiving any text.
        return preview.update(current.epoch, decoderStep, hypothesis) != null
    }

    /** Pull on render. A closed or replaced route cannot retrieve the current session's preview. */
    @Synchronized fun currentPreview(key: Route): LocalCaptionPreview.View? =
        if (route?.key === key) preview.current() else null

    /** Only for the optional review-only canary, while the exact original utterance is current.
     * A caller must admit PCM only after ARCHIVED, never on rejected/duplicate writes. */
    @Synchronized fun retryIdentity(key: Utterance): DeferredRecognitionQueue.Key? {
        val state = utterance ?: return null
        val active = session ?: return null
        if (state.key !== key) return null
        return DeferredRecognitionQueue.Key(active.storageId, state.sequence, state.spokenAt)
    }

    @Synchronized fun discard(key: Utterance): Boolean {
        if (utterance?.key !== key) return false
        endUtterance()
        return true
    }

    @Synchronized fun submitFinal(key: Utterance, decoderStep: Long, text: String, evidence: Evidence): Outcome {
        val state = utterance ?: return Outcome.REJECTED
        val active = session ?: return Outcome.REJECTED
        if (state.key !== key || decoderStep <= state.lastUpdate ||
            evidence == Evidence.UNVERIFIED || !validFinalText(text)) return Outcome.REJECTED

        val result = sink.appendFinal(active.storageId, state.sequence, state.spokenAt, text,
            evidence == Evidence.CONFIRMED_CAPTION)
        return when (result) {
            Write.INSERTED -> { endUtterance(); Outcome.ARCHIVED }
            Write.ALREADY_EXISTS -> { endUtterance(); Outcome.REJECTED }
            // Do not hold final text in the adapter; caller may resubmit exactly while route is active.
            Write.TEMPORARILY_UNAVAILABLE -> Outcome.RETRY_REQUIRED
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
        route?.let { preview.clear(it.epoch) }
        route = null
        utterance = null
    }
}
