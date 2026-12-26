package kr.kivilab.appbot.ui

import android.content.Context
import java.util.concurrent.atomic.AtomicReference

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
    @Volatile private var loading = false

    /** Korean is the only model here; the English lane has no engine yet. */
    fun current(language: LiveLanguage): StreamingAsr? = if (language == LiveLanguage.KOREAN) ready.get() else null

    /** Loads off the capture worker; the first utterances may still use the earlier preview. */
    fun load(context: Context) {
        if (ready.get() != null || loading || !packaged) return
        loading = true
        val root = context.applicationContext.noBackupFilesDir.resolve("offline-models")
        Thread({
            try {
                val files = DictationCanaryModels.stream.map { (model, _) ->
                    root.resolve(model.sha256 + ".model").takeIf { it.isFile && it.length() == model.size }
                }
                if (files.all { it != null }) {
                    val path = files.map { checkNotNull(it).absolutePath }
                    val handle = DictationStreamNative.create(path[0], path[1], path[2], path[3], 2)
                    if (handle != 0L) ready.set(Native(handle))
                }
            } finally { loading = false }
        }, "appbot-dictation-stream-load").start()
    }

    private class Native(private val handle: Long) : StreamingAsr {
        @Synchronized override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> =
            parse(checkNotNull(DictationStreamNative.feed(handle, pcm, offset, count)))
        @Synchronized override fun reset() = DictationStreamNative.reset(handle)
    }

    internal fun parse(bytes: ByteArray): List<StreamingAsr.Token> = bytes.toString(Charsets.UTF_8).split('\n')
        .mapNotNull { line ->
            val tab = line.indexOf('\t')
            val start = if (tab > 0) line.substring(0, tab).toFloatOrNull() else null
            start?.let { StreamingAsr.Token(it, line.substring(tab + 1)) }
        }
}
