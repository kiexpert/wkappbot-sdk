package kr.kivilab.appbot.ui

import android.content.Context
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The on-device streaming recognizer. Present only when its libraries are packaged AND the four pinned model files were
 * downloaded and verified; otherwise every caller keeps the earlier Whisper preview. One per app process.
 */
internal object DictationStreamEngine {
    /** True when this APK carries the engine libraries. */
    val packaged: Boolean by lazy {
        try {
            System.loadLibrary("onnxruntime")
            System.loadLibrary("sherpa-onnx-c-api")
            System.loadLibrary("wk_dictation_stream")
            true
        } catch (_: LinkageError) { false }
    }

    private val ready = AtomicReference<StreamingAsr?>()
    private val loading = AtomicBoolean(false)
    private val integrity = StreamModelIntegrity()

    // This checks files only, off-main by the caller; current() is native readiness.
    fun verifiedFiles(context: Context): StreamModelIntegrity.FilesState = integrity.filesState(
        context.noBackupFilesDir.toPath().resolve("offline-models"), DictationCanaryModels.stream.map { it.first })

    fun current(): StreamingAsr? = ready.get()

    /** Loads off the capture worker; the first utterances may still use the earlier preview. */
    fun load(context: Context) {
        if (ready.get() != null || !loading.compareAndSet(false, true)) return
        // The previous load may have published after our first readiness read.
        if (ready.get() != null) { loading.set(false); return }
        val root = context.applicationContext.noBackupFilesDir.resolve("offline-models")
        Thread({
            try {
                if (!packaged) return@Thread
                val handle = integrity.createVerified(root.toPath(), DictationCanaryModels.stream.map { it.first },
                    create = { files ->
                        val path = files.map { it.toAbsolutePath().toString() }
                        DictationStreamNative.create(path[0], path[1], path[2], path[3], 2)
                    }, discard = { if (it != 0L) DictationStreamNative.destroy(it) })
                if (handle != null && handle != 0L) ready.set(Native(handle))
            } catch (_: RuntimeException) { /* Keep the existing Whisper fallback. */ }
            catch (_: LinkageError) { /* Engine unavailable; no native readiness claim. */ }
            finally { loading.set(false) }
        }, "appbot-dictation-stream-load").start()
    }

    private class Native(private val handle: Long) : StreamingAsr {
        @Synchronized override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> =
            parse(checkNotNull(DictationStreamNative.feed(handle, pcm, offset, count)))
        @Synchronized override fun reset() = DictationStreamNative.reset(handle)
        @Synchronized override fun finish(): List<StreamingAsr.Token> =
            parse(checkNotNull(DictationStreamNative.finish(handle)))
    }

    internal fun parse(bytes: ByteArray): List<StreamingAsr.Token> = bytes.toString(Charsets.UTF_8).split('\n')
        .mapNotNull { line ->
            val tab = line.indexOf('\t')
            val start = if (tab > 0) line.substring(0, tab).toFloatOrNull() else null
            start?.let { StreamingAsr.Token(it, line.substring(tab + 1)) }
        }
}
