package kr.kivilab.appbot.ui

/**
 * Runs only on the capture worker. The trusted installed recognizer is synchronous and
 * offline, never retains the borrowed PCM array, and discards all acoustic context on reset.
 * This class does not choose a recognizer or start Android capture by itself.
 */
internal class OfflineDictationPipeline(
    private val results: OfflineDictationResults,
    private val lifecycle: DictationCaptureLifecycle,
    owner: DictationCaptureLifecycle.Capture,
    source: LocalPcmCapture.Source,
    private val authorized: () -> Boolean,
    private val recognizer: Recognizer,
    private val canary: DeferredReviewCanary? = null,
    private val whisperWindow: ExplicitWhisperWindow? = null,
) : AutoCloseable {
    interface Recognizer {
        fun acceptPcm16(pcm: ShortArray, length: Int): Observation
        fun acceptPcm16(pcm: ShortArray, length: Int,
            onProbe: ((ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> Unit)?,
        ): Observation = acceptPcm16(pcm, length)
        val betweenUtterances: Boolean get() = false
        fun reset()
    }

    sealed interface Observation {
        data object None : Observation
        data object Discard : Observation
        data class Partial(val text: String) : Observation
        data class Endpoint(val text: String, val evidence: OfflineDictationResults.Evidence) : Observation
    }

    enum class Outcome { QUIET, PREVIEW, ARCHIVED, FINAL_NOT_SAVED, CLOSED }

    private var route: OfflineDictationResults.Route? = null
    private var utterance: OfflineDictationResults.Utterance? = null
    private var step = 0L
    private var outcome = Outcome.QUIET
    private val pump = LocalPcmCapture(lifecycle, owner, source, authorized, consume = ::consume)

    /** True while queued audio is still being drained (see [LocalPcmCapture.backlogged]). */
    val backlogged: Boolean get() = pump.backlogged
    val backlogLevel: DictationBacklogMonitor.Level get() = pump.backlogLevel

    fun advance(): Outcome {
        outcome = Outcome.QUIET
        return when (pump.tick()) {
            LocalPcmCapture.Tick.CLOSED -> {
                clearRoute()
                Outcome.CLOSED
            }
            LocalPcmCapture.Tick.WAIT -> {
                if (lifecycle.state != DictationCaptureLifecycle.State.LISTENING) clearRoute()
                whisperWindow?.expireOrCancel(backlogLevel == DictationBacklogMonitor.Level.KEEPING_UP)
                if (authorized() && lifecycle.state == DictationCaptureLifecycle.State.LISTENING &&
                    route != null && recognizer.betweenUtterances && backlogLevel == DictationBacklogMonitor.Level.KEEPING_UP
                ) {
                    if (whisperWindow?.tryStart(freshBoundary = true) == true) recognizer.reset()
                }
                Outcome.QUIET
            }
            LocalPcmCapture.Tick.FRAME -> outcome
        }
    }

    fun currentPreview(): LocalCaptionPreview.View? = route?.let(results::currentPreview)

    private fun consume(current: OfflineDictationResults.Route, frame: ShortArray, length: Int) {
        if (route !== current) {
            clearRoute()
            route = current
        }
        if (whisperWindow?.consume(frame,length,backlogLevel == DictationBacklogMonitor.Level.KEEPING_UP) { borrowed,count,probe ->
                check(authorized())
                val identity=archiveEndpoint(current,
                    Observation.Endpoint(probe.reviewText,OfflineDictationResults.Evidence.CONFIRMED_REVIEW), needIdentity=true)
                if (identity != null && authorized() && canary?.mayProbe() == true) canary.admit(identity,borrowed,count,probe)
                identity
            } == true) {
            check(authorized())
            if (!whisperWindow.isCapturing()) recognizer.reset()
            return
        }
        whisperWindow?.expireOrCancel(backlogLevel == DictationBacklogMonitor.Level.KEEPING_UP)
        val obs = if (canary?.mayProbe() == true) recognizer.acceptPcm16(frame, length) { borrowed, count, probe ->
            check(authorized())
            val text = probe.reviewText
            val obs = Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
            val identity = archiveEndpoint(current, obs, needIdentity = true)
            if (identity != null && authorized()) {
                canary.admit(identity, borrowed, count, probe,
                    allowAcousticHint = pump.refreshBacklogEstimate() == DictationBacklogMonitor.Level.KEEPING_UP)
            }
        } else recognizer.acceptPcm16(frame, length)
        check(authorized()) // Decode can outlast the authorization observed at the time of the read.
        when (obs) {
            Observation.None -> Unit
            Observation.Discard -> endUtterance()
            is Observation.Partial -> {
                val key = currentUtterance(current) ?: return
                if (results.partial(key, step++, obs.text, audioBacked = true)) outcome = Outcome.PREVIEW
            }
            is Observation.Endpoint -> { archiveEndpoint(current, obs, needIdentity = false) }
        }
    }

    private fun archiveEndpoint(current: OfflineDictationResults.Route, obs: Observation.Endpoint,
        needIdentity: Boolean): DeferredRecognitionQueue.Key? {
        if (obs.evidence == OfflineDictationResults.Evidence.UNVERIFIED) {
            endUtterance(); return null
        }
        val key = currentUtterance(current) ?: return null
        val identity = if (needIdentity) results.retryIdentity(key) else null
        val order = step++
        var result = results.submitFinal(key, order, obs.text, obs.evidence)
        if (result == OfflineDictationResults.Outcome.RETRY_REQUIRED) {
            check(authorized())
            result = results.submitFinal(key, order, obs.text, obs.evidence)
        }
        outcome = if (result == OfflineDictationResults.Outcome.ARCHIVED) Outcome.ARCHIVED else Outcome.FINAL_NOT_SAVED
        endUtterance()
        return if (result == OfflineDictationResults.Outcome.ARCHIVED) identity else null
    }

    /** Internal canary seam only. Calling code must guarantee no new live capture PCM
     * can accumulate for the entire bounded retry (a transient zero read is NOT such proof).
     * Existing live Android capture cannot currently guarantee that; no production caller. */
    fun retryAtQuiescentWindow(quiescentGuaranteed: Boolean, abort: () -> Unit,
        retryDecode: (ShortArray, () -> Boolean) -> String?): DeferredRecognitionQueue.ReviewOnlyCandidate? {
        if (!authorized()) { canary?.close(); return null }
        if (lifecycle.state != DictationCaptureLifecycle.State.LISTENING) {
            canary?.clearRoute(); return null
        }
        if (!quiescentGuaranteed || route == null || backlogged ||
            backlogLevel != DictationBacklogMonitor.Level.KEEPING_UP || !recognizer.betweenUtterances) return null
        return canary?.retry(abort, retryDecode)
    }

    fun mayShowRetry(candidate: DeferredRecognitionQueue.ReviewOnlyCandidate): Boolean {
        if (!authorized()) { canary?.close(); return false }
        return route != null && canary?.mayShow(candidate) == true
    }

    private fun currentUtterance(current: OfflineDictationResults.Route): OfflineDictationResults.Utterance? =
        utterance ?: results.beginUtterance(current)?.also { utterance = it }

    private fun endUtterance() {
        utterance?.let(results::discard)
        utterance = null
        step = 0L
    }

    private fun clearRoute() {
        if (route == null) return
        endUtterance()
        route = null
        canary?.clearRoute()
        whisperWindow?.clearRoute()
        recognizer.reset()
    }

    override fun close() {
        try {
            pump.close()
        } finally {
            try { clearRoute() } finally { try { canary?.close() } finally { whisperWindow?.close() } }
        }
    }
}
