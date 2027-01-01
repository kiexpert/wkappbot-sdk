package kr.kivilab.appbot.ui
/**
 * Runs only on the frame worker (only a [Observation.PendingFinal] decodes beside it, with [asyncFinals]). The trusted installed recognizer is synchronous and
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
    asyncFinals: Boolean = false,
    /** A sentence ended and awaits its decode, then left that state: for the on-screen row. */
    private val onFinalWaiting: (Any, OfflineDictationResults.Route, LocalCaptionPreview.View?) -> Unit = { _, _, _ -> },
    private val onFinalDone: (Any) -> Unit = {},
    /** The decoded text of a sentence, handed over before its live row is released. */
    private val onFinalText: (Any, String) -> Unit = { _, _ -> },
    /** The sentence is in the archive under this identity; called before [onFinalDone]. */
    private val onSaved: (Any, DeferredRecognitionQueue.Key) -> Unit = { _, _ -> },
    finalBoundSamples: Int = DictationFinalQueue.BOUND_SAMPLES,
    /** One call for each sentence offered to the archive: whether it was saved, and whether its text is the live words. */
    private val onSubmitted: (archived: Boolean, fromLive: Boolean) -> Unit = { _, _ -> },
    trackFinalConfig: TrackFinalQueue.Config? = null,
    /** Live words of the sentence awaiting its final as its row shows them now (late words included); null if none. */
    private val liveTextNow: (Any) -> String? = { null },
    /** Additive reason counters beside [onSubmitted]: they never replace or change what those totals count. */
    private val onReason: (DictationLiveStats.Reason) -> Unit = {},
    /** Outcome of the Whisper-vs-SenseVoice final arbitration ([DictationFusion]); counted separately from [onReason]. */
    private val onFusion: (DictationFusion.Outcome) -> Unit = {},
    /** How many times the phrase repeated in the last folded final ([foldRepeatedFinal]); the text itself is never passed. */
    private val onRepeatCollapsed: (Int) -> Unit = {},
    candidateOutput: WkHushRank15Capture.Output? = null,
    /** Audio of a sentence just admitted to the archive, for the app-private clip ring. The receiver copies what it keeps before returning; [pcm] is wiped right after. */
    private val onFinalClip: (id: String, atMs: Long, text: String, pcm: ShortArray, count: Int) -> Unit = { _, _, _, _, _ -> },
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
        /** A finished sentence whose decode has not run yet. Owns its PCM copy until [wipe]. */
        class PendingFinal(
            val pcm: ShortArray,
            private val probe: ((ShortArray, Int) -> OfflineWhisperSession.LexicalProbe?)?,
            private val plain: (ShortArray, Int) -> Observation,
        ) : Observation {
            /** Set by the pipeline just before the hand-off: this decode's time limit, 0 = none. */
            var limitMs: Int = 0
            /** Set by the recognizer when this sentence's live row words came from the whole-clip window engine (SenseVoice). */
            var liveWindowWords: Boolean = false
            /** Diagnostic only, measured on the final queue thread (appbot-offline-final): the last decode gave no text after reaching [limitMs]. */
            @Volatile var limitHit: Boolean = false
                private set
            fun decode(): Decoded? {
                val started = System.nanoTime()
                val decoded = FinalDecodeLimit.within(limitMs) { decodeNow() }
                limitHit = decoded == null && limitMs > 0 && System.nanoTime() - started >= limitMs.toLong() * 1_000_000L
                return decoded
            }
            val hasLexicalProbe: Boolean get() = probe != null
            private fun decodeNow(): Decoded? {
                if (probe != null) return probe.invoke(pcm, pcm.size)?.let {
                    if (rejectsRepeatLoop(it.reviewText)) return@let null
                    Decoded(Endpoint(it.reviewText, OfflineDictationResults.Evidence.CONFIRMED_REVIEW), it)
                }
                val result = plain(pcm, pcm.size) as? Endpoint ?: return null
                if (rejectsRepeatLoop(result.text)) return null
                return Decoded(if (result.evidence == OfflineDictationResults.Evidence.CONFIRMED_CAPTION)
                    result.copy(evidence = OfflineDictationResults.Evidence.CONFIRMED_REVIEW) else result, null)
            }
            /** A bounded decode is one greedy pass: a text that only repeats a phrase gives no text, so the sentence keeps
             * its live words as the engine's own re-read did. An unbounded decode keeps its re-read ladder and its text. */
            private fun rejectsRepeatLoop(text: String): Boolean =
                limitMs > 0 && hasRepeatLoop(text, pcm.size * 1000L / SAMPLE_RATE_HZ)
            fun wipe() { pcm.fill(0) }
        }
    }
    /** What one final decode produced; [probe] is present only for the lexical review path. */
    data class Decoded(val endpoint: Observation.Endpoint, val probe: OfflineWhisperSession.LexicalProbe?)
    enum class Outcome { QUIET, PREVIEW, ARCHIVED, FINAL_NOT_SAVED, CLOSED }
    private val parallel = if (asyncFinals && trackFinalConfig != null) TrackFinalQueue(finalBoundSamples, trackFinalConfig) else null
    private val finals = if (asyncFinals && parallel == null) DictationFinalQueue(finalBoundSamples) else null
    /** Written by the frame worker; the final-decode thread reads it for timing admission only. */
    @Volatile private var route: OfflineDictationResults.Route? = null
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
        onBacklog, onCaptureEnded, capacityFrames, onBalance = { recognizer.frameBalance(it) },
        candidateOutput = candidateOutput) else null
    private fun routeCurrent(current: OfflineDictationResults.Route) =
        authorized() && current.isAuthorized() && (asyncPump?.isCurrentRoute(current) ?: true)
    private fun keepingUpNow(refresh: Boolean = false): Boolean {
        if (refresh) pump?.refreshBacklogEstimate()
        return (asyncPump?.currentPressureLevel ?: backlogLevel) == DictationBacklogMonitor.Level.KEEPING_UP
    }
    fun queueSnapshot(): DictationQueueSnapshot? = asyncPump?.snapshot()?.copy(finalBacklog = parallel?.backlog ?: finals?.backlog)
    /** Optional live partials never contend with an already queued endpoint. */
    fun canPreviewNow(): Boolean = routeForPresentation() != null && keepingUpNow() && !backlogged &&
        finals?.idle != false && parallel?.idle != false // a preview would wait for the final decode on the shared decoder

    /** True while queued audio is still being drained (see [LocalPcmCapture.backlogged]). */
    val backlogged: Boolean get() = asyncPump?.backlogged ?: checkNotNull(pump).backlogged
    val backlogLevel: DictationBacklogMonitor.Level get() = asyncPump?.backlogLevel ?: checkNotNull(pump).backlogLevel

    fun advance(): Outcome {
        outcome = Outcome.QUIET
        finals?.drain(::applyFinal)
        parallel?.drain(::applyFinal)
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
                outcome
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
                    Observation.Endpoint(probe.reviewText,OfflineDictationResults.Evidence.CONFIRMED_REVIEW), needIdentity=true,
                    audioMs = count * 1000L / SAMPLE_RATE_HZ, pcm = borrowed, pcmCount = count)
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
            val identity = archiveEndpoint(current, obs, needIdentity = true, audioMs = count * 1000L / SAMPLE_RATE_HZ,
                pcm = borrowed, pcmCount = count)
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
            is Observation.PendingFinal -> deferFinal(current, obs)
        }
    }

    /** Reserves the sentence's place in the archive order, then hands its decode to the second thread. */
    private fun deferFinal(current: OfflineDictationResults.Route, pending: Observation.PendingFinal) {
        val queue = finals
        val key = if (queue == null && parallel == null) null else currentUtterance(current)
        val view = results.currentPreview(current) // read before defer() clears the preview
        if (key == null || !results.defer(key)) {
            pending.wipe(); endUtterance(); return
        }
        val order = step
        utterance = null
        step = 0L
        onFinalWaiting(key, current, view)
        val liveText = view?.let { it.stable + it.tentative }
        // Live words on screen bound the decode in time; without them the decode is unlimited, so no speech is lost.
        pending.limitMs = if (liveText.isNullOrBlank()) 0 else finalTimeLimitMs(pending.pcm.size)
        val final = DictationFinalQueue.Final(current, key, order, pending, liveText)
        if (parallel != null) parallel.submit(final, { routeCurrent(current) }, ::applyFinal, ::archiveFromLive)
        else checkNotNull(queue).submit(final, { routeCurrent(current) }, ::applyFinal, ::archiveFromLive)
    }

    /** The waiting audio reached its bound, or the final decode heard no words: keep the sentence as a review-only entry of
     * its live words, including words the window read that ended late. */
    private fun archiveFromLive(final: DictationFinalQueue.Final) {
        try {
            val text = liveTextNow(final.key) ?: final.liveText ?: return
            if (routeCurrent(final.route)) submitToArchive(final.route, final.key, final.order,
                Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW), fromLive = true,
                clipPcm = final.pending.pcm, clipCount = final.pending.pcm.size)
        } finally { finished(final) }
    }

    private fun finished(final: DictationFinalQueue.Final) {
        results.discard(final.key) // no-op once archived; a refused sentence is dropped, never retried later
        onFinalDone(final.key)
    }

    private fun applyFinal(final: DictationFinalQueue.Final, decoded: Decoded?) {
        val current = final.route
        if (!routeCurrent(current)) { finished(final); return }
        // The row's words as they show now, including words the live window read after the sentence ended.
        val live = liveTextNow(final.key) ?: final.liveText
        // Final queue outcome, applied on the frame worker: reported under the final_queue thread tag.
        if (final.pending.limitHit) onReason(DictationLiveStats.Reason.FINAL_LIMIT_HIT)
        // No text from the decode (time limit reached, or nothing heard): live words on screen still become the entry.
        if (decoded == null) {
            if (live.isNullOrBlank()) {
                onReason(DictationLiveStats.Reason.DROPPED_NO_LIVE)
                finished(final)
            } else {
                onReason(DictationLiveStats.Reason.FROM_LIVE_DECODE_NULL)
                archiveFromLive(final)
            }
            return
        }
        // Whisper can fill a short final with the same phrase over and over: keep the phrase once when it is faster
        // than a person can say it. The audio length is the decoded sentence's own.
        val audioMs = final.pending.pcm.size * 1000L / SAMPLE_RATE_HZ
        val folded = foldRepeatedFinal(decoded.endpoint.text, audioMs)
        val text = folded.text
        if (folded.repeats > 0) {
            onReason(DictationLiveStats.Reason.COLLAPSED_REPEAT_LOOP)
            onRepeatCollapsed(folded.repeats)
        }
        // Words that were recognized and shown live are not thrown away for an empty final or a remark such as "(music)".
        if (!live.isNullOrBlank() && text.let { it.isBlank() || isBracketRemarkOnly(it) }) {
            archiveFromLive(final)
            return
        }
        val probe = decoded.probe
        // Very low Whisper token confidence against a sane whole-clip SenseVoice reading: arbitration, never a decode change.
        val fusion = DictationFusion.decide(text, probe?.evidence, live, final.pending.liveWindowWords, audioMs)
        if (fusion?.outcome == DictationFusion.Outcome.SENSE_VOICE_USED) {
            onFusion(DictationFusion.Outcome.SENSE_VOICE_USED)
            try {
                // Counted as an ordinary final (finals), not as the decode-failure fallback finals_from_live_words.
                submitToArchive(current, final.key, final.order,
                    Observation.Endpoint(fusion.text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW),
                    fromLive = false, clipPcm = final.pending.pcm, clipCount = final.pending.pcm.size)
            } finally { finished(final) }
            return
        }
        var altForReview: String? = null
        when (fusion?.outcome) {
            DictationFusion.Outcome.WHISPER_WITH_ALT ->
                if (canary?.keepsAlternatives() == true) {
                    altForReview = fusion?.altText
                    onFusion(DictationFusion.Outcome.WHISPER_WITH_ALT)
                } else onFusion(DictationFusion.Outcome.WHISPER_KEPT) // no review store: no alt was kept
            DictationFusion.Outcome.WHISPER_KEPT -> onFusion(DictationFusion.Outcome.WHISPER_KEPT)
            else -> Unit // null (no comparison) or SENSE_VOICE_USED handled above
        }
        onFinalText(final.key, text)
        val identity = if (probe != null) results.retryIdentity(final.key) else null
        val result = try { submitToArchive(current, final.key, final.order, decoded.endpoint.copy(text = text),
            clipPcm = final.pending.pcm, clipCount = final.pending.pcm.size) }
        finally { finished(final) } // the live row goes in the same step as the archive entry arrives
        if (result != OfflineDictationResults.Outcome.ARCHIVED || identity == null || probe == null) return
        if (routeCurrent(current) && canary?.mayProbe() == true) {
            canary.admit(identity, final.pending.pcm, final.pending.pcm.size, probe,
                allowAcousticHint = keepingUpNow(refresh = true),
                optionalCurrent = { routeCurrent(current) && keepingUpNow() }, altText = altForReview)
        }
    }

    private fun archiveEndpoint(current: OfflineDictationResults.Route, obs: Observation.Endpoint,
        needIdentity: Boolean, audioMs: Long? = null, pcm: ShortArray? = null, pcmCount: Int = 0): DeferredRecognitionQueue.Key? {
        if (!routeCurrent(current)) return null
        if (obs.evidence == OfflineDictationResults.Evidence.UNVERIFIED) {
            endUtterance(); return null
        }
        val key = currentUtterance(current) ?: return null
        val identity = if (needIdentity) results.retryIdentity(key) else null
        // A caller that knows the decoded audio passes its length; without one (null) the text stays as decoded.
        val folded = foldRepeatedFinal(obs.text, audioMs)
        if (folded.repeats > 0) {
            onReason(DictationLiveStats.Reason.COLLAPSED_REPEAT_LOOP)
            onRepeatCollapsed(folded.repeats)
        }
        val result = submitToArchive(current, key, step++, obs.copy(text = folded.text), clipPcm = pcm, clipCount = pcmCount)
        endUtterance()
        return if (result == OfflineDictationResults.Outcome.ARCHIVED) identity else null
    }

    /** Archive admission remains synchronous with the existing route guard. Null: the route was lost. */
    private fun submitToArchive(current: OfflineDictationResults.Route, key: OfflineDictationResults.Utterance,
        order: Long, obs: Observation.Endpoint, fromLive: Boolean = false,
        clipPcm: ShortArray? = null, clipCount: Int = 0): OfflineDictationResults.Outcome? {
        // Frame worker, archive stage: the drop reasons below are reported under the archive thread tag.
        // A final that is only a bracketed remark is not speech: it is dropped and counted like a discarded clip.
        if (isBracketRemarkOnly(obs.text)) {
            outcome = Outcome.FINAL_NOT_SAVED
            onSubmitted(false, fromLive)
            onReason(DictationLiveStats.Reason.DROPPED_BRACKET_REMARK)
            return OfflineDictationResults.Outcome.REJECTED
        }
        // A filler-only final ("음", "- 음.", "어어") never becomes a normal sentence line: it starts a filler line, and joins
        // the previous filler line with ", " when that line is close and short enough ([DictationFillerFilter]).
        val filler = DictationFillerFilter.fillerOnlyLine(obs.text)
        val identity = results.retryIdentity(key) // read before the write ends this utterance
        if (filler != null) return submitFiller(current, key, order, filler, obs.evidence, fromLive, identity)
        // No audio is consumed here: the measured input span is explicitly zero.
        fun tryArchive(): OfflineDictationResults.Outcome {
            val work = { results.submitFinal(key, order, obs.text, obs.evidence) }
            return workerTiming?.measure(DictationWorkerTiming.Stage.ARCHIVE, 0,
                { routeCurrent(current) }, work) ?: work()
        }
        var result = tryArchive()
        if (result == OfflineDictationResults.Outcome.RETRY_REQUIRED) {
            check(authorized())
            if (!routeCurrent(current)) return null
            result = tryArchive()
        }
        outcome = if (result == OfflineDictationResults.Outcome.ARCHIVED) Outcome.ARCHIVED else Outcome.FINAL_NOT_SAVED
        if (result == OfflineDictationResults.Outcome.ARCHIVED) {
            identity?.let { onSaved(key, it) }
            if (identity != null && clipPcm != null && clipCount > 0) {
                // Clip saving is isolated: a throw here must not change the archived sentence or the capture loop.
                try {
                    onFinalClip(DictationClipRingStore.idFor(identity.sequence, identity.spokenAt), identity.spokenAt,
                        obs.text, clipPcm, clipCount)
                } catch (_: Throwable) {}
            }
        }
        onSubmitted(result == OfflineDictationResults.Outcome.ARCHIVED, fromLive)
        if (result != OfflineDictationResults.Outcome.ARCHIVED) onReason(DictationLiveStats.Reason.DROPPED_ARCHIVE_REFUSAL)
        return result
    }

    /** Archive stage for a filler-only final: joined into the previous filler line (no new line), or its own filler line. */
    private fun submitFiller(current: OfflineDictationResults.Route, key: OfflineDictationResults.Utterance,
        order: Long, filler: String, evidence: OfflineDictationResults.Evidence, fromLive: Boolean,
        identity: DeferredRecognitionQueue.Key?): OfflineDictationResults.Outcome? {
        fun tryArchive(): OfflineDictationResults.FillerOutcome {
            val work = { results.submitFiller(key, order, filler, evidence) }
            return workerTiming?.measure(DictationWorkerTiming.Stage.ARCHIVE, 0,
                { routeCurrent(current) }, work) ?: work()
        }
        var result = tryArchive()
        if (result == OfflineDictationResults.FillerOutcome.RETRY_REQUIRED) {
            check(authorized())
            if (!routeCurrent(current)) return null
            result = tryArchive()
        }
        return when (result) {
            OfflineDictationResults.FillerOutcome.MERGED -> {
                // No new archive line: the previous filler line now holds this sound. Only the reason counter moves.
                outcome = Outcome.ARCHIVED
                onReason(DictationLiveStats.Reason.MERGED_FILLER)
                OfflineDictationResults.Outcome.ARCHIVED
            }
            OfflineDictationResults.FillerOutcome.INSERTED -> {
                outcome = Outcome.ARCHIVED
                identity?.let { onSaved(key, it) }
                onSubmitted(true, fromLive)
                OfflineDictationResults.Outcome.ARCHIVED
            }
            OfflineDictationResults.FillerOutcome.REJECTED, OfflineDictationResults.FillerOutcome.RETRY_REQUIRED -> {
                outcome = Outcome.FINAL_NOT_SAVED
                onSubmitted(false, fromLive)
                onReason(DictationLiveStats.Reason.DROPPED_ARCHIVE_REFUSAL)
                OfflineDictationResults.Outcome.REJECTED
            }
        }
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
        parallel?.revoke(::finished)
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
            try { finals?.close() } finally {
                try { clearRoute() } finally { try { parallel?.close() } finally { try { canary?.close() } finally { whisperWindow?.close() } } }
            }
        }
    }
}

private val BRACKET_REMARK = Regex("""\([^()]*\)|\[[^\[\]]*\]""")

/** 16 kHz: the sample count of a final's audio read as milliseconds. */
private const val SAMPLE_RATE_HZ = 16_000L

/** True when the final holds at least one bracketed remark and nothing else, such as "(끝)" or "[음악]".
 * A final that mixes words and brackets is kept unchanged; a blank final is not a remark. */
internal fun isBracketRemarkOnly(text: String): Boolean {
    if (text.isBlank()) return false
    return BRACKET_REMARK.containsMatchIn(text) && BRACKET_REMARK.replace(text, "").isBlank()
}

/** Time limit of a final decode in ms: 5 s, or 1.5 times its audio at 16 samples per ms, whichever is longer. */
internal fun finalTimeLimitMs(samples: Int): Int = maxOf(5_000L, samples * 3L / 32).toInt()

/** Time limit of the final decode running on the final thread; the native decode reads it per call. 0 = none. */
internal object FinalDecodeLimit {
    private val current = ThreadLocal.withInitial { 0 }
    fun ms(): Int = current.get()
    fun <T> within(ms: Int, block: () -> T): T {
        val previous = current.get()
        current.set(ms)
        try { return block() } finally { current.set(previous) }
    }
}
