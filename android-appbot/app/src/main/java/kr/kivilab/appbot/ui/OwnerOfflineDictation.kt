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
    private val activeDecoder = AtomicReference<OfflineWhisperSession?>()
    private val latestPreview = AtomicReference<LocalCaptionPreview.View?>()
    private val activeWindow = AtomicReference<ExplicitWhisperWindow?>()
    private val activeReview = AtomicReference<WhisperReviewStore.Capture?>()

    /** The capture source currently has one stream and no speaker labels. UI only. */
    fun currentPreview(): LocalCaptionPreview.View? =
        latestPreview.get().takeUnless { stopping.get() }

    fun requestWhisperWindow(): Boolean = !stopping.get() && activeWindow.get()?.request() == true
    fun whisperWindowView(): ExplicitWhisperWindow.View? = activeWindow.get()?.view().takeUnless { stopping.get() }

    fun requestStop() {
        stopping.set(true)
        latestPreview.set(null)
        activeReview.getAndSet(null)?.close()
        activeWindow.getAndSet(null)?.close()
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
                        val recorder = AndroidDictationPcmSource.open(app, permitted) ?: return@execute
                        source = recorder
                        if (!permitted()) return@execute
                        val review = WhisperReviewStore.current.begin(permitted)
                        run.activeReview.set(review)
                        if (!permitted()) return@execute
                        // Owner opt-in selects one lexical-probe decode, never a second live decode.
                        // Continuous capture is not quiescent: do not retain retry PCM or invoke retry here.
                        val canary = review?.let {
                            DeferredReviewCanary(true, permitted, retryThreshold = .55,
                                review = it, retainRetryPcm = false)
                        }
                        val window = ExplicitWhisperWindow(permitted, decode = decoder::probeLexicalReview)
                        run.activeWindow.set(window)
                        if (!permitted()) { window.close(); return@execute }
                        val graph = OfflineDictationPipeline(results, controller, owner, recorder, permitted,
                            BoundedOfflineUtterance(availableDetector, decoder::decodeReviewOnly,
                                decoder::probeLexicalReview), canary, window)
                        pipeline = graph
                        source = null
                        var notified = false
                        DictationBacklog.level = DictationBacklogMonitor.Level.KEEPING_UP
                        while (permitted() && graph.advance() != OfflineDictationPipeline.Outcome.CLOSED) {
                            run.latestPreview.set(graph.currentPreview().takeIf { permitted() })
                            if (!notified && controller.state == DictationCaptureLifecycle.State.LISTENING) {
                                onListening()
                                notified = true
                            }
                            // Catch up after a slow decode without pausing; idle at the usual pace otherwise.
                            DictationBacklog.level = graph.backlogLevel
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
                        } finally {
                            try {
                                try {
                                    capture?.let { lifecycle?.stop(it) }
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
