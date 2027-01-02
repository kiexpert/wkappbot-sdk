package kr.kivilab.appbot.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs the actual on-device capture/acoustic/archive graph when explicitly handed
 * a current, system-authorized microphone foreground session. Does not start a
 * service, obtain a permission, publish a notice, or expose text to the keyboard.
 *
 * Shipped path: wkhush acoustic only. No external ASR/sentence model, whisper.cpp
 * session, live word engine, review overlay or fusion can be opened from here —
 * there is no opt-in flag to pass.
 */
internal class OwnerOfflineDictation private constructor() {
    private val stopping = AtomicBoolean(false)
    private val stereoMode = AtomicReference(DictationStereoTrial.Mode.TRYING)
    fun currentStereoMode(): DictationStereoTrial.Mode? = stereoMode.get().takeUnless { stopping.get() }
    private val startupDiagnostic = AtomicReference<StereoCaptureContract.StartupDiagnostic?>()
    fun currentStereoStartupDiagnostic(): StereoCaptureContract.StartupDiagnostic? =
        startupDiagnostic.get().takeUnless { stopping.get() }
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
    // App-private clip ring worker: saves the audio of archived sentences off the capture thread.
    private val activeClipRing = AtomicReference<DictationClipArchiver?>()
    private val activeLocalRank15 = AtomicReference<Rank15LocalCaptureOutput?>()
    private val activeDecoder = AtomicReference<WkhushDecoderHost?>()
    private val activeUtteranceDecoder = AtomicReference<WkhushUtteranceDecoder?>()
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
        activeLocalRank15.getAndSet(null)?.close()
    }

    companion object {
        fun start(
            context: Context,
            ownerRequested: Boolean,
            visibleAtRequest: Boolean,
            microphoneFgsCurrent: () -> Boolean,
            vadModel: OfflineWhisperSession.Model,
            worker: Executor,
            onListening: () -> Unit,
            afterClose: () -> Unit,
        ): OwnerOfflineDictation? {
            val app = context.applicationContext
            val run = OwnerOfflineDictation()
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
                        // Silero VAD is an optional metric only: a missing/corrupt model or a native open
                        // failure never blocks dictation start or the wkhush token collection.
                        val vadMetric = try {
                            OfflineSileroDetector.open(root, vadModel, permitted)
                        } catch (_: RuntimeException) { null }
                        catch (_: LinkageError) { null }
                        ownedDetector = vadMetric
                        // Voice print is a separate, allowed analysis beside the wkhush acoustic path.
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
                        // Explicit owner-enabled capture and current microphone FGS only.
                        // Private observation setup is asynchronous; never wait for its DB.
                        val localRank15 = Rank15LocalCaptureOutput.open(app) {
                            permitted() && owner.isAuthorized()
                        }
                        run.activeLocalRank15.set(localRank15)
                        if (!permitted()) { run.activeLocalRank15.getAndSet(null)?.close(); return@execute }
                        lateinit var graph: OfflineDictationPipeline
                        fun timingRoute(): OfflineDictationResults.Route? = graph.routeForPresentation()
                        fun <T> measure(stage: DictationWorkerTiming.Stage, count: Int, work: () -> T): T {
                            val route = timingRoute()
                            return run.workerTiming.measure(stage, count,
                                { route != null && timingRoute() === route }, work)
                        }
                        DictationBacklog.level = DictationBacklogMonitor.Level.KEEPING_UP
                        val onProgress: (DictationLiveProgress?) -> Unit = { progress ->
                            run.presentation.progress(graph.routeForPresentation(), progress)
                        }
                        val onVoice: (ShortArray, Boolean) -> Unit = { pcm, ended ->
                            val utterance = run.presentation.current()?.ordinal
                            if (utterance != null && permitted() && SpeakerEmbeddingEngine.ready) run.speakers.voice(utterance, pcm, ended)
                            else pcm.fill(0)
                        }
                        // Pure wkhush syllable decoder (.wkdec) host: verifies and loads the installed
                        // package, or honestly reports no package. Without one the path is unchanged
                        // (no decode, no text, no final) and no external model is ever asked.
                        val decoderHost = WkhushDecoderHost.boot(WkhushDecoderHost.root(app.noBackupFilesDir))
                        run.activeDecoder.set(decoderHost)
                        val utteranceDecoder = decoderHost.createUtteranceDecoder()
                        run.activeUtteranceDecoder.set(utteranceDecoder)
                        // The one shipped recognizer: pure wkhush acoustic path. Boundaries come from the
                        // frame's physical rhythm; Silero is only an optional probability metric. No external
                        // ASR, probe, review overlay or fusion hook exists here; the only text source is the
                        // pure-token wkhush syllable decoder when a .wkdec package is loaded.
                        val recognizer = DictationRecognizerComposition.wkhushOnly(
                            vadMetric = vadMetric,
                            retainLeadingAudio = true,
                            onProgress = onProgress, onVoice = onVoice,
                            onVadProbability = DictationLiveStats.current::vadProbability,
                            wrapDetector = { detector ->
                                MeasuredVadDetector(detector) { work ->
                                    measure(DictationWorkerTiming.Stage.VAD, DictationPcmRing.FRAME_SAMPLES, work)
                                }
                            },
                            decoder = utteranceDecoder)
                        graph = OfflineDictationPipeline(results, controller, owner, recorder, permitted,
                            recognizer,
                            asynchronousCapture = true,
                            // No deferred final decode exists on the wkhush-only path: there is no final queue to feed.
                            asyncFinals = false,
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
                            onRepeatCollapsed = DictationLiveStats.current::repeatCollapsed,
                            onBacklog = { DictationBacklog.level = it },
                            onCaptureEnded = { run.requestStop() },
                            workerTiming = run.workerTiming,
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
                            // The decoder's native handles belong to this worker: close them here.
                            run.activeUtteranceDecoder.getAndSet(null)?.close()
                            run.activeDecoder.getAndSet(null)?.close()
                        } finally {
                            try {
                                try {
                                    capture?.let { lifecycle?.stop(it) }
                                    run.activeCapture.set(null)
                                } finally {
                                    ownedDetector?.close()
                                }
                            } finally {
                                afterClose()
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
