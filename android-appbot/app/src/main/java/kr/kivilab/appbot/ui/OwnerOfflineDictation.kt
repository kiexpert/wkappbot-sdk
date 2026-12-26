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
    private val activeCapture = AtomicReference<DictationCaptureLifecycle.Capture?>()
    private val activeGraph = AtomicReference<OfflineDictationPipeline?>()
    // One worker publishes the recognized preview and its own current acoustic
    // progress together. Never attach the capture pump's global queued sound.
    private data class SourcePreview(val route: OfflineDictationResults.Route,
        val view: LocalCaptionPreview.View, val progress: DictationLiveProgress?)
    private val latestPreview = AtomicReference<SourcePreview?>()
    private val presentationRoute = AtomicReference<OfflineDictationResults.Route?>()
    private val liveProgress = AtomicReference<Pair<OfflineDictationResults.Route, DictationLiveProgress>?>()
    private val workerTiming = DictationWorkerTiming()
    private val activeReview = AtomicReference<WhisperReviewStore.Capture?>()

    /** The capture source currently has one stream and no speaker labels. UI only. */
    fun currentPreview(): LocalCaptionPreview.View? =
        latestPreview.get()?.takeIf { it.route.isAuthorized() && !stopping.get() }?.view

    fun liveSnapshot(): DictationLiveRows.Snapshot? {
        if (stopping.get()) return null
        val attached = latestPreview.get()?.takeIf { it.route.isAuthorized() }
        val rows = listOfNotNull(attached?.let {
            DictationLiveRows.Row(null, it.view, it.progress, DictationLiveRows.SourceState.ACTIVE)
        })
        val progress = liveProgress.get()?.takeIf { it.first.isAuthorized() }?.second
        val graph = activeGraph.get()
        val capture = graph?.captureLiveProgress()
        val display = DictationLiveRows.selectProgress(progress, graph?.backlogged == true) { capture }
        val stages = DictationLiveRows.runningStages(progress, capture != null, workerTiming.activeStage())
        if (stopping.get()) return null
        return DictationLiveRows.Snapshot(rows, display, captureActive = presentationRoute.get()?.isAuthorized() == true, stages = stages)
    }

    fun captureQueueSnapshot(): DictationQueueSnapshot? {
        if (stopping.get()) return null
        return activeGraph.get()?.queueSnapshot()?.copy(workerTiming = workerTiming.snapshot())
            ?.takeUnless { stopping.get() }
    }

    fun requestStop() {
        stopping.set(true)
        activeCapture.get()?.revoke() // nonblocking result admission cutoff before native cancellation
        activeGraph.get()?.requestStop()
        latestPreview.set(null)
        presentationRoute.set(null)
        liveProgress.set(null)
        activeReview.getAndSet(null)?.close()
        activeDecoder.get()?.stop()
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
                    var lifecycle: DictationCaptureLifecycle? = null
                    var capture: DictationCaptureLifecycle.Capture? = null
                    try {
                        if (!permitted()) return@execute
                        val root = app.noBackupFilesDir.toPath().resolve("offline-models")
                        val availableDetector = OfflineSileroDetector.open(root, vadModel, permitted)
                            ?: return@execute
                        ownedDetector = availableDetector
                        val decoder = OfflineWhisperSession.open(
                            root, model, permitted,
                        ) ?: return@execute
                        run.activeDecoder.set(decoder)
                        if (!permitted()) return@execute
                        val results = privateOfflineDictationResults(app)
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
                        val review = WhisperReviewStore.current.beginAuthorizedDefault(permitted)
                        run.activeReview.set(review)
                        if (!permitted()) return@execute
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
                            DeferredReviewCanary(true, permitted, retryThreshold = .55,
                                review = it, retainRetryPcm = false,
                                measureAcoustic = { count, work ->
                                    measure(DictationWorkerTiming.Stage.ACOUSTIC_HINT, count, work)
                                })
                        }
                        DictationBacklog.level = DictationBacklogMonitor.Level.KEEPING_UP
                        graph = OfflineDictationPipeline(results, controller, owner, recorder, permitted,
                            BoundedOfflineUtterance(MeasuredVadDetector(availableDetector) { work ->
                                measure(DictationWorkerTiming.Stage.VAD, DictationPcmRing.FRAME_SAMPLES, work)
                            }, { pcm, count ->
                                measure(DictationWorkerTiming.Stage.PLAIN_ASR, count) { decoder.decodeReviewOnly(pcm, count) }
                            }, { pcm, count ->
                                measure(DictationWorkerTiming.Stage.LEXICAL_ASR, count) { decoder.probeLexicalReview(pcm, count) }
                            }, retainLeadingAudio = true,
                                onWeakCandidate = { if (graph.routeForPresentation() != null) review?.noteAcousticCandidate() },
                                onProgress = { progress ->
                                    val current = graph.routeForPresentation()
                                    run.presentationRoute.set(current)
                                    run.liveProgress.set(current?.let { route -> progress?.let { route to it } })
                                },
                                livePreview = LiveWordPreviewCadence(
                                    decode = { pcm, count ->
                                        measure(DictationWorkerTiming.Stage.LIVE_PREVIEW, count) { decoder.decodeLivePrefix(pcm, count) }
                                    },
                                    canAttempt = { permitted() && graph.canPreviewNow() },
                                )), canary,
                            asynchronousCapture = true,
                            onBacklog = { DictationBacklog.level = it },
                            onCaptureEnded = { run.requestStop() },
                            workerTiming = run.workerTiming)
                        pipeline = graph
                        run.activeGraph.set(graph)
                        source = null
                        var notified = false
                        while (permitted() && graph.advance() != OfflineDictationPipeline.Outcome.CLOSED) {
                            // Worker publishes the currently authorized route even between
                            // actual utterances. UI never reads the worker-confined route field.
                            run.presentationRoute.set(graph.waitingRouteForPresentation().takeIf { permitted() })
                            val text = graph.currentLivePreview().takeIf { permitted() }
                            // Both observations come from this same worker advance:
                            // the recognizer clears progress and text on endpoint/reset.
                            val previewProgress = run.liveProgress.get()
                            run.latestPreview.set(text?.let { (route, view) ->
                                SourcePreview(route, view, previewProgress?.takeIf {
                                    it.first === route && it.second.stage == DictationLiveProgress.Stage.COLLECTING
                                }?.second)
                            })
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
                            pipeline?.close() ?: source?.close()
                            run.activeGraph.set(null)
                        } finally {
                            try {
                                try {
                                    capture?.let { lifecycle?.stop(it) }
                                    run.activeCapture.set(null)
                                } finally {
                                    run.activeDecoder.getAndSet(null)?.close()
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
