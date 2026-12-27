package kr.kivilab.appbot.ui

/**
 * Runs only on the decoder worker. The trusted installed recognizer is synchronous and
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
    asynchronousCapture: Boolean = false,
    onBacklog: (DictationBacklogMonitor.Level) -> Unit = {},
    onCaptureEnded: () -> Unit = {},
    capacityFrames: Int = 4_500,
    private val workerTiming: DictationWorkerTiming? = null,
) : AutoCloseable {
    interface Recognizer {
        fun acceptPcm16(pcm: ShortArray, length: Int): Observation
        fun acceptPcm16(pcm: ShortArray, length: Int,
            onProbe: ((ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> Unit)?,
        ): Observation = acceptPcm16(pcm, length)
        val betweenUtterances: Boolean get() = false
        val presentationIdleSettled: Boolean get() = false
        /** Channel balance (dB) of the frame about to be accepted; null for mono. */
        fun frameBalance(db: Float?) {}
        fun reset()
    }

    sealed interface Observation {
        data object None : Observation
        data object Discard : Observation
        data class Partial(val text: String, val words: List<LiveWord> = emptyList()) : Observation
        data class Endpoint(val text: String, val evidence: OfflineDictationResults.Evidence) : Observation
    }

    enum class Outcome { QUIET, PREVIEW, ARCHIVED, FINAL_NOT_SAVED, CLOSED }

    private var route: OfflineDictationResults.Route? = null
    private var utterance: OfflineDictationResults.Utterance? = null
    private var step = 0L
    private var outcome = Outcome.QUIET
    private var frameObservedAt: Long? = null
    private val pump = if (!asynchronousCapture) LocalPcmCapture(lifecycle, owner, source, authorized, ::consume) else null
    private val asyncPump = if (asynchronousCapture) AsyncDictationPump(lifecycle, owner, source, authorized,
        { current, frame, length, gap, observedAt ->
            if (gap) clearRoute()
            frameObservedAt = observedAt
            consume(current, frame, length)
        },
        onBacklog, onCaptureEnded, capacityFrames, onBalance = { recognizer.frameBalance(it) }) else null

    private fun routeCurrent(current: OfflineDictationResults.Route) =
        authorized() && current.isAuthorized() && (asyncPump?.isCurrentRoute(current) ?: true)
    private fun keepingUpNow(refresh: Boolean = false): Boolean {
        if (refresh) pump?.refreshBacklogEstimate()
        return (asyncPump?.currentPressureLevel ?: backlogLevel) == DictationBacklogMonitor.Level.KEEPING_UP
    }
    fun queueSnapshot(): DictationQueueSnapshot? = asyncPump?.snapshot()

    /** Optional live partials never contend with an already queued endpoint. */
    fun canPreviewNow(): Boolean = routeForPresentation() != null && keepingUpNow() && !backlogged

    /** True while queued audio is still being drained (see [LocalPcmCapture.backlogged]). */
    val backlogged: Boolean get() = asyncPump?.backlogged ?: checkNotNull(pump).backlogged
    val backlogLevel: DictationBacklogMonitor.Level get() = asyncPump?.backlogLevel ?: checkNotNull(pump).backlogLevel

    fun advance(): Outcome {
        outcome = Outcome.QUIET
        return when (asyncPump?.tick() ?: checkNotNull(pump).tick()) {
            LocalPcmCapture.Tick.CLOSED -> {
                clearRoute()
                Outcome.CLOSED
            }
            LocalPcmCapture.Tick.WAIT -> {
                if (lifecycle.state != DictationCaptureLifecycle.State.LISTENING || route?.let { !routeCurrent(it) } == true) clearRoute()
                whisperWindow?.expireOrCancel(keepingUpNow())
                if (authorized() && lifecycle.state == DictationCaptureLifecycle.State.LISTENING &&
                    route != null && recognizer.betweenUtterances && keepingUpNow()
                ) {
                    if (whisperWindow?.tryStart(freshBoundary = true) == true) recognizer.reset()
                }
                Outcome.QUIET
            }
            LocalPcmCapture.Tick.FRAME -> outcome
        }
    }

    fun routeForPresentation(): OfflineDictationResults.Route? = route?.takeIf(::routeCurrent)

    /** UI-only: after observed genuine quiet, collapse an empty waiting line.
     * Endpoint archive admission already happened exactly once. No save/flush here. */
    fun waitingRouteForPresentation(): OfflineDictationResults.Route? =
        routeForPresentation()?.takeUnless { recognizer.presentationIdleSettled }

    fun currentLivePreview(): Pair<OfflineDictationResults.Route, LocalCaptionPreview.View>? =
        routeForPresentation()?.let { current -> results.currentPreview(current)?.let { current to it } }

    fun currentPreview(): LocalCaptionPreview.View? = currentLivePreview()?.second

    fun captureLiveProgress(): DictationLiveProgress? = asyncPump?.captureLiveProgress()

    /** Worker only, from inside the recognizer's end of utterance: show the last live words before the final decode blocks. */
    fun publishTail(partial: Observation.Partial) {
        val current = route?.takeIf(::routeCurrent) ?: return
        val key = currentUtterance(current) ?: return
        results.partial(key, step++, partial.text, audioBacked = true, words = partial.words)
    }

    private fun consume(current: OfflineDictationResults.Route, frame: ShortArray, length: Int) {
        if (!routeCurrent(current)) return
        if (route !== current) {
            clearRoute()
            route = current
        }
        if (whisperWindow?.consume(frame,length,keepingUpNow()) { borrowed,count,probe ->
                check(authorized())
                val identity=archiveEndpoint(current,
                    Observation.Endpoint(probe.reviewText,OfflineDictationResults.Evidence.CONFIRMED_REVIEW), needIdentity=true)
                if (identity != null && routeCurrent(current) && canary?.mayProbe() == true) {
                    canary.admit(identity, borrowed, count, probe,
                        allowAcousticHint = keepingUpNow(refresh = true),
                        optionalCurrent = { routeCurrent(current) && keepingUpNow() })
                }
                identity
            } == true) {
            check(authorized())
            if (!routeCurrent(current)) { clearRoute(); return }
            if (!whisperWindow.isCapturing()) recognizer.reset()
            return
        }
        whisperWindow?.expireOrCancel(keepingUpNow())
        val obs = if (canary?.mayProbe() == true) recognizer.acceptPcm16(frame, length) { borrowed, count, probe ->
            check(authorized())
            val text = probe.reviewText
            val obs = Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
            val identity = archiveEndpoint(current, obs, needIdentity = true)
            if (identity != null && routeCurrent(current)) {
                canary.admit(identity, borrowed, count, probe,
                    allowAcousticHint = keepingUpNow(refresh = true),
                    optionalCurrent = { routeCurrent(current) && keepingUpNow() })
            }
        } else recognizer.acceptPcm16(frame, length)
        check(authorized()) // Decode can outlast the authorization observed at the time of the read.
        if (!routeCurrent(current)) { clearRoute(); return }
        when (obs) {
            Observation.None -> Unit
            Observation.Discard -> endUtterance()
            is Observation.Partial -> {
                val key = currentUtterance(current) ?: return
                if (results.partial(key, step++, obs.text, audioBacked = true, words = obs.words)) outcome = Outcome.PREVIEW
            }
            is Observation.Endpoint -> { archiveEndpoint(current, obs, needIdentity = false) }
        }
    }

    private fun archiveEndpoint(current: OfflineDictationResults.Route, obs: Observation.Endpoint,
        needIdentity: Boolean): DeferredRecognitionQueue.Key? {
        if (!routeCurrent(current)) return null
        if (obs.evidence == OfflineDictationResults.Evidence.UNVERIFIED) {
            endUtterance(); return null
        }
        val key = currentUtterance(current) ?: return null
        val identity = if (needIdentity) results.retryIdentity(key) else null
        val order = step++
        // Archive admission remains synchronous with the existing route guard.
        // No audio is consumed here: the measured input span is explicitly zero.
        fun tryArchive(): OfflineDictationResults.Outcome {
            val work = { results.submitFinal(key, order, obs.text, obs.evidence) }
            return workerTiming?.measure(DictationWorkerTiming.Stage.ARCHIVE, 0,
                { routeCurrent(current) }, work) ?: work()
        }
        var result = tryArchive()
        if (result == OfflineDictationResults.Outcome.RETRY_REQUIRED) {
            check(authorized())
            if (!routeCurrent(current)) { endUtterance(); return null }
            result = tryArchive()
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
        if (asyncPump != null || !quiescentGuaranteed || route == null || backlogged ||
            backlogLevel != DictationBacklogMonitor.Level.KEEPING_UP || !recognizer.betweenUtterances) return null
        return canary?.retry(abort, retryDecode)
    }

    fun mayShowRetry(candidate: DeferredRecognitionQueue.ReviewOnlyCandidate): Boolean {
        if (!authorized()) { canary?.close(); return false }
        return route?.let(::routeCurrent) == true && canary?.mayShow(candidate) == true
    }

    private fun currentUtterance(current: OfflineDictationResults.Route): OfflineDictationResults.Utterance? =
        utterance ?: results.beginUtterance(current, frameObservedAt)?.also { utterance = it }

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

    /** Wake/revoke asynchronous producer without blocking caller on cleanup. */
    fun requestStop() { asyncPump?.requestStop() }

    override fun close() {
        try {
            asyncPump?.close() ?: pump?.close()
        } finally {
            try { clearRoute() } finally { try { canary?.close() } finally { whisperWindow?.close() } }
        }
    }
}
