package kr.kivilab.appbot.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs the actual on-device capture/decoder/archive graph when explicitly handed
 * a current, system-authorized microphone foreground session. Does not start a
 * service, obtain a permission, publish a notice, or expose text to the keyboard.
 */
internal class OwnerOfflineDictation private constructor() {
    private val stopping = AtomicBoolean(false)
    private val stereoMode = AtomicReference(DictationStereoTrial.Mode.TRYING)
    fun currentStereoMode(): DictationStereoTrial.Mode? = stereoMode.get().takeUnless { stopping.get() }
    private val startupDiagnostic = AtomicReference<StereoCaptureContract.StartupDiagnostic?>()
    fun currentStereoStartupDiagnostic(): StereoCaptureContract.StartupDiagnostic? =
        startupDiagnostic.get().takeUnless { stopping.get() }
    private val activeDecoder = AtomicReference<OfflineWhisperSession?>()
    private val activeFinalPool = AtomicReference<TrackFinalPool?>()
    private val activeCapture = AtomicReference<DictationCaptureLifecycle.Capture?>()
    private val activeGraph = AtomicReference<OfflineDictationPipeline?>()
    // Actual VAD progress and recognized prefixes share one utterance snapshot.
    private val presentation = SingleRouteLivePresentation<OfflineDictationResults.Route>()
    // Wall time the ended row waits for its final decode; shown in the live status badge only.
    private val correctingWait = DictationStatusBadge.CorrectingWait()
    private val workerTiming = DictationWorkerTiming()
    private val metricHistory = DictationMetricHistory()
    private val streamDiagnostics = StreamRecognitionDiagnostics(currentRoute = {
        activeGraph.get()?.routeForPresentation()?.takeUnless { stopping.get() }
    })
    private val activeReview = AtomicReference<WhisperReviewStore.Capture?>()
    // App-private clip ring worker: saves the audio of archived sentences off the capture thread.
    private val activeClipRing = AtomicReference<DictationClipArchiver?>()
    private val activeRankAdvisory = AtomicReference<Rank15AdvisoryWorker?>()
    private val activeLocalRank15 = AtomicReference<Rank15LocalCaptureOutput?>()
    /** Anonymous voice numbers of this capture only; forgotten when it stops. */
    private val speakers = LiveUtteranceSpeakers(embed = SpeakerEmbeddingEngine::embed)

    /** The words being spoken now, without a speaker. UI only. */
    fun currentPreview(): LocalCaptionPreview.View? {
        val observed = presentation.current() ?: return null
        return observed.view?.takeIf {
            observed.route.isAuthorized() && !stopping.get() && presentation.isCurrent(observed)
        }
    }

    fun liveSnapshot(): DictationLiveRows.Snapshot? {
        // The route can remain authorized across an endpoint/new utterance.
        // A bounded second read rejects a stale exact utterance observation.
        repeat(2) {
            if (stopping.get()) return null
            val observed = presentation.current()
            if (observed != null && !observed.route.isAuthorized()) return null
            val held = presentation.held()
            val utterances = held.filter { it.first.isAuthorized() }.map { it.second } + listOfNotNull(observed?.row())
            val rows = if (SpeakerEmbeddingEngine.ready) LiveSpeakerRows.named(utterances, speakers::of) else utterances
            val progress = observed?.progress
            val graph = activeGraph.get()
            val capture = graph?.captureLiveProgress()
            val display = DictationLiveRows.selectProgress(progress, graph?.backlogged == true) { capture }
            val stages = DictationLiveRows.runningStages(progress, capture != null, workerTiming.activeStage())
            // Numbers dictation_status already publishes: live rows, queue, silent streams, lexical-probe timing.
            val queue = graph?.queueSnapshot()
            val lexical = workerTiming.snapshot().lexicalAsr
            val stats = DictationLiveStats.current.snapshot()
            val correctingMs = correctingWait.observe(stats.lines.filter { it.correcting }.map { it.utterance }.distinct())
            val badge = DictationStatusBadge.from(rows.size, queue?.pendingSamples,
                queue?.droppedFrames, queue?.droppedSamples, stats.silentStreams,
                lexical.totalWallUs, lexical.totalAudioMs, correctingMs,
                diagnostics = DictationStatusBadge.Diagnostics(queue?.peakMillis?.toLong(), lexical.count.toLong(),
                    lexical.lastMs.toLong(), lexical.maxMs.toLong()), history = metricHistory.snapshot(), acoustic = queue?.acousticTracks)
            if (stopping.get() || observed?.route?.isAuthorized() == false) return null
            if (presentation.isCurrent(observed) && presentation.held() === held)
                return DictationLiveRows.Snapshot(rows, display, captureActive = observed != null, stages = stages, badge = badge)
        }
        return null
    }

    fun captureQueueSnapshot(): DictationQueueSnapshot? {
        if (stopping.get()) return null
        return activeGraph.get()?.queueSnapshot()?.copy(workerTiming = workerTiming.snapshot(),
            streamRecognition = streamDiagnostics.snapshot())
            ?.takeUnless { stopping.get() }
    }

    fun requestStop() {
        stopping.set(true)
        activeCapture.get()?.revoke() // nonblocking result admission cutoff before native cancellation
        DictationLiveStats.current.stop()
        metricHistory.close()
        activeGraph.get()?.requestStop()
        presentation.stop()
        SavedSentenceSpeakers.current.settle() // before the voices are forgotten
        speakers.close()
        activeRankAdvisory.getAndSet(null)?.close()
        activeLocalRank15.getAndSet(null)?.close()
        activeReview.getAndSet(null)?.close()
        activeDecoder.get()?.stop()
        activeFinalPool.get()?.cancel()
    }

    companion object {
        fun start(
            context: Context,
            ownerRequested: Boolean,
            visibleAtRequest: Boolean,
            microphoneFgsCurrent: () -> Boolean,
            model: OfflineWhisperSession.Model,
            vadModel: OfflineWhisperSession.Model,
            worker: Executor,
            onListening: () -> Unit,
            afterClose: () -> Unit,
            trackProof: TrackFinalPool.DeviceProof? = null,
            /** Default false = pure wkhush acoustic path; true only by the owner's explicit external-ASR opt-in. */
            externalAsr: Boolean = false,
        ): OwnerOfflineDictation? {
            val app = context.applicationContext
            val run = OwnerOfflineDictation()
            val asrMode = DictationAsrPolicy.mode(externalAsr)
            val permitted = {
                !run.stopping.get() && microphoneFgsCurrent() &&
                    app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            }
            if (!ownerRequested || !visibleAtRequest || !permitted()) return null
            try {
                worker.execute {
                    var ownedDetector: BoundedOfflineUtterance.Detector? = null
                    var source: AndroidDictationPcmSource? = null
                    var pipeline: OfflineDictationPipeline? = null
                    var clipArchiver: DictationClipArchiver? = null
                    var lifecycle: DictationCaptureLifecycle? = null
                    var capture: DictationCaptureLifecycle.Capture? = null
                    try {
                        if (!permitted()) return@execute
                        val root = app.noBackupFilesDir.toPath().resolve("offline-models")
                        val availableDetector = OfflineSileroDetector.open(root, vadModel, permitted)
                            ?: return@execute
                        ownedDetector = availableDetector
                        // Default (wkhush-only): no whisper.cpp model is opened, so the final decode,
                        // lexical probe, prefix preview and review canary never exist on that path.
                        val decoder = if (DictationAsrPolicy.opensWhisperFinal(asrMode))
                            OfflineWhisperSession.open(root, model, permitted) ?: return@execute
                        else null
                        if (decoder != null) run.activeDecoder.set(decoder)
                        val trackPool = if (DictationAsrPolicy.opensWhisperFinal(asrMode))
                            trackProof?.let { TrackFinalPool.open(app,root,model,permitted,it) } else null
                        run.activeFinalPool.set(trackPool)
                        // External live sentence engines (SenseVoice whole-clip, streaming Zipformer) load only on the opt-in.
                        if (DictationAsrPolicy.loadsExternalLiveText(asrMode)) {
                            DictationStreamEngine.load(app)
                            DictationWindowEngine.load(app)
                        }
                        SpeakerEmbeddingEngine.load(app)
                        if (!permitted()) return@execute
                        val results = privateOfflineDictationResults(app)
                        clipArchiver = AndroidDictationClipRing.openArchiver(app)
                        run.activeClipRing.set(clipArchiver)
                        val controller = DictationCaptureLifecycle(results)
                        lifecycle = controller
                        val owner = controller.start(
                            explicitlyEnabled = true, activityVisible = true,
                            micGranted = permitted(), microphoneForegroundServiceReady = microphoneFgsCurrent(),
                        ) ?: return@execute
                        capture = owner
                        run.activeCapture.set(owner)
                        if (!permitted()) { owner.revoke(); return@execute }
                        val recorder = AndroidDictationPcmSource.open(app, permitted,
                            onDiagnostic = { run.startupDiagnostic.set(it) }) { run.stereoMode.set(it) } ?: return@execute
                        source = recorder
                        if (!permitted()) return@execute
                        val review = if (DictationAsrPolicy.keepsWhisperReview(asrMode)) {
                            WhisperReviewStore.current.beginAuthorizedDefault(permitted).also(run.activeReview::set)
                        } else null
                        if (!permitted()) return@execute
                        // Explicit owner-enabled capture and current microphone FGS only.
                        // Private observation setup is asynchronous; never wait for its DB.
                        val localRank15 = Rank15LocalCaptureOutput.open(app) {
                            permitted() && owner.isAuthorized()
                        }
                        run.activeLocalRank15.set(localRank15)
                        if (!permitted()) { run.activeLocalRank15.getAndSet(null)?.close(); return@execute }
                        // Default metadata within the already authorized session selects one lexical-probe decode, never a second live decode.
                        // Continuous capture is not quiescent: do not retain retry PCM or invoke retry here.
                        lateinit var graph: OfflineDictationPipeline
                        fun timingRoute(): OfflineDictationResults.Route? = graph.routeForPresentation()
                        fun <T> measure(stage: DictationWorkerTiming.Stage, count: Int, work: () -> T): T {
                            val route = timingRoute()
                            return run.workerTiming.measure(stage, count,
                                { route != null && timingRoute() === route }, work)
                        }
                        val canary = review?.let {
                            // Current lexical probe is not syllable aligned. Qualification and
                            // a trusted provider are both required; no production provider yet.
                            val alignment = Rank15AdvisoryContract.productionAlignment()
                            val rank = if (Rank15AdvisoryContract.productQualified() && alignment != null)
                                Rank15AdvisoryWorker(Rank15AdvisoryContract.bundled, permitted) {
                                    Rank15AdvisoryContract.BundledEngine.open(
                                        { app.assets.open(Rank15PublicCandidateBundle.ASSET_PATH) },
                                        { app.assets.open(Rank15ObservationArchive.ASSET_PATH) },
                                    )
                                } else null
                            run.activeRankAdvisory.set(rank)
                            if (!permitted()) run.activeRankAdvisory.getAndSet(null)?.close()
                            DeferredReviewCanary(true, permitted, retryThreshold = .55,
                                review = it, retainRetryPcm = false,
                                measureAcoustic = { count, work ->
                                    measure(DictationWorkerTiming.Stage.ACOUSTIC_HINT, count, work)
                                }, rankAdvisory = rank, rankAlignment = alignment)
                        }
                        DictationBacklog.level = DictationBacklogMonitor.Level.KEEPING_UP
                        val detector = MeasuredVadDetector(availableDetector) { work ->
                            measure(DictationWorkerTiming.Stage.VAD, DictationPcmRing.FRAME_SAMPLES, work)
                        }
                        val onWeakCandidate: () -> Unit = { if (graph.routeForPresentation() != null) review?.noteAcousticCandidate() }
                        val onProgress: (DictationLiveProgress?) -> Unit = { progress ->
                            run.presentation.progress(graph.routeForPresentation(), progress)
                        }
                        val onVoice: (ShortArray, Boolean) -> Unit = { pcm, ended ->
                            val utterance = run.presentation.current()?.ordinal
                            if (utterance != null && permitted() && SpeakerEmbeddingEngine.ready) run.speakers.voice(utterance, pcm, ended)
                            else pcm.fill(0)
                        }
                        val recognizer = if (DictationAsrPolicy.opensWhisperFinal(asrMode)) {
                            val whisper = checkNotNull(decoder)
                            BoundedOfflineUtterance(detector, { pcm, count ->
                                measure(DictationWorkerTiming.Stage.PLAIN_ASR, count) { whisper.decodeReviewOnly(pcm, count) }
                            }, { pcm, count ->
                                measure(DictationWorkerTiming.Stage.LEXICAL_ASR, count) { whisper.probeLexicalReview(pcm, count) }
                            }, retainLeadingAudio = true,
                                onWeakCandidate = onWeakCandidate,
                                onProgress = onProgress,
                                livePreview = LiveWordPreviewCadence(
                                    decode = { pcm, count ->
                                        measure(DictationWorkerTiming.Stage.LIVE_PREVIEW, count) { whisper.decodeLivePrefix(pcm, count) }
                                    },
                                    canAttempt = { (permitted() && graph.canPreviewNow()).also(run.streamDiagnostics::fallbackCheck) },
                                ),
                                // Word-by-word row while the model is present; the Whisper preview above stays the fallback.
                                liveStream = CountedLiveWordStream(StreamingLiveWords(run.streamDiagnostics) {
                                    // A model downloaded while listening is picked up at one of the next utterances.
                                    if (permitted()) DictationWindowEngine.current(app) ?: DictationStreamEngine.current() else null
                                },
                                    DictationLiveStats.current),
                                deferFinals = true,
                                onLiveTail = { tail ->
                                    graph.publishTail(tail)
                                    run.presentation.advanced(graph.waitingRouteForPresentation(), graph.currentLivePreview())
                                },
                                onVoice = onVoice,
                                lateWords = run.presentation::lateWords)
                        } else {
                            // Default: pure wkhush acoustic path. No decode, probe, preview or live-text engine is wired.
                            DictationRecognizerComposition.wkhushOnly(detector, retainLeadingAudio = true,
                                onWeakCandidate = onWeakCandidate, onProgress = onProgress, onVoice = onVoice)
                        }
                        graph = OfflineDictationPipeline(results, controller, owner, recorder, permitted,
                            recognizer, canary,
                            asynchronousCapture = true,
                            // No deferred final decode exists on the wkhush-only path: there is no final queue to feed.
                            asyncFinals = DictationAsrPolicy.opensWhisperFinal(asrMode),
                            onFinalWaiting = run.presentation::hold,
                            onFinalDone = run.presentation::release,
                            onFinalText = run.presentation::finalized,
                            onSaved = { key, saved ->
                                run.presentation.ordinalOf(key)?.let { utterance ->
                                    SavedSentenceSpeakers.current.link(saved) { run.speakers.of(utterance) }
                                }
                            },
                            onSubmitted = DictationLiveStats.current::submitted,
                            onReason = DictationLiveStats.current::reason,
                            onFusion = DictationLiveStats.current::fusion,
                            onRepeatCollapsed = DictationLiveStats.current::repeatCollapsed,
                            onBacklog = { DictationBacklog.level = it },
                            onCaptureEnded = { run.requestStop() },
                            workerTiming = run.workerTiming,
                            trackFinalConfig = trackPool?.config { key ->
                                run.presentation.heldOrdinal(key)?.let(run.speakers::confirmedOf)
                            },
                            // A timed-out final falls back to the row's words as they show now, late words included.
                            liveTextNow = run.presentation::waitingText,
                            candidateOutput = localRank15,
                            // The archived sentence's PCM is copied and encoded on the clip worker; never blocks capture.
                            onFinalClip = { id, atMs, text, pcm, count ->
                                run.activeClipRing.get()?.offer(id, atMs, text, pcm, count)
                            })
                        pipeline = graph
                        run.activeGraph.set(graph)
                        source = null
                        var notified = false
                        DictationLiveStats.current.start()
                        while (permitted() && graph.advance() != OfflineDictationPipeline.Outcome.CLOSED) {
                            run.metricHistory.sampleIfDue(permitted) {
                                val q = graph.queueSnapshot() ?: return@sampleIfDue null
                                val l = run.workerTiming.snapshot().lexicalAsr
                                DictationMetricHistory.Values(q.pendingSamples.toLong() * 1000L / 16_000L,
                                    if (l.totalAudioMs > 0) l.totalWallUs / 1000f / l.totalAudioMs else null,
                                    q.acousticTracks?.counts?.active, q.acousticTracks?.counts?.spawned)
                            }
                            // Same-route decoder result is attached only to an already
                            // observed VAD utterance. A reset/end cannot resurrect old preview.
                            run.presentation.advanced(
                                graph.waitingRouteForPresentation().takeIf { permitted() },
                                graph.currentLivePreview().takeIf { permitted() },
                            )
                            canary?.drainRankAdvisory()
                            DictationLiveStats.current.observe(run.presentation, permitted(), run.speakers::of)
                            if (!notified && controller.state == DictationCaptureLifecycle.State.LISTENING) {
                                onListening()
                                notified = true
                            }
                            // Catch up after a slow decode without pausing; idle at the usual pace otherwise.
                            if (!graph.backlogged) Thread.sleep(12)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (_: RuntimeException) {
                        // Do not put filenames or recognition text in an error log.
                    } finally {
                        run.requestStop()
                        try {
                            // Producers close first, then the clip worker drains: pipeline.close() only revokes the route
                            // and cancels pending finals (it archives nothing new), while the archiver keeps every clip
                            // already offered before the stop and waits at most 1.5 s for those saves.
                            try {
                                pipeline?.close() ?: source?.close()
                            } finally {
                                try { clipArchiver?.close() } finally { run.activeClipRing.set(null) }
                            }
                            run.activeGraph.set(null)
                        } finally {
                            try {
                                try {
                                    capture?.let { lifecycle?.stop(it) }
                                    run.activeCapture.set(null)
                                } finally {
                                    try { run.activeFinalPool.getAndSet(null)?.close() } finally {
                                        run.activeDecoder.getAndSet(null)?.close()
                                    }
                                }
                            } finally {
                                try { ownedDetector?.close() } finally { afterClose() }
                            }
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                return null
            }
            return run
        }
    }
}
