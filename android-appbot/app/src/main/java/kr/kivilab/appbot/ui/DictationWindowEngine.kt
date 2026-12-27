package kr.kivilab.appbot.ui

import android.content.Context
import android.os.Process
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The whole-clip live word recognizer (SenseVoice by FunAudioLLM / Alibaba Group, FunASR Model License 1.1). Present only
 * when its two pinned files were downloaded on the owner's tap; otherwise the streaming recognizer keeps its place.
 */
internal object DictationWindowEngine {
    const val MODEL_ID = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
    private val ready = AtomicReference<StreamingAsr?>()
    // Stays true after a failed load: a file that does not open is not tried at every utterance.
    private val tried = AtomicBoolean()

    fun current(): StreamingAsr? = ready.get()

    /** The engine, or null after starting to load it when its files are here. Cheap: two file lookups. */
    fun current(context: Context): StreamingAsr? = ready.get() ?: null.also { load(context) }

    /** Loads off the capture worker; until then the streaming recognizer serves. */
    fun load(context: Context) {
        if (tried.get() || !DictationStreamEngine.packaged) return
        val root = context.applicationContext.noBackupFilesDir.resolve("offline-models")
        val files = DictationCanaryModels.window.mapNotNull { (model, _) ->
            root.resolve(model.sha256 + ".model").takeIf { it.isFile && it.length() == model.size }
        }
        if (files.size < DictationCanaryModels.window.size || !tried.compareAndSet(false, true)) return
        Thread({
            // The recognizer's own threads take over the priority of the thread that makes them. The words on screen go
            // before the sentence decode, which uses every core for many seconds (see cpp/dictation/bridge.cpp).
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            val handle = try {
                DictationWindowNative.create(files[0].absolutePath, files[1].absolutePath, 2)
            } catch (_: LinkageError) { 0L } // an older library without this part
            if (handle != 0L) {
                val worker = Executors.newSingleThreadExecutor { work ->
                    Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                        work.run()
                    }, "appbot-dictation-window").apply { isDaemon = true }
                }
                ready.set(LiveWindowAsr({ pcm, count ->
                    DictationStreamEngine.parse(checkNotNull(DictationWindowNative.decode(handle, pcm, count)))
                }, worker))
            }
        }, "appbot-dictation-window-load").start()
    }
}
