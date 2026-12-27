package kr.kivilab.appbot.ui

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/** The on-device voice measure behind the speaker lines. Present only when its library is packaged AND its pinned file was
 * downloaded and verified; otherwise the live rows stay as they are without speakers. One per app process. */
internal object SpeakerEmbeddingEngine {
    @Volatile private var handle = 0L
    private val loading = AtomicBoolean()

    val ready: Boolean get() = handle != 0L

    fun load(context: Context) {
        if (ready || !DictationStreamEngine.packaged || !loading.compareAndSet(false, true)) return
        val model = DictationCanaryModels.speaker.first
        val file = context.applicationContext.noBackupFilesDir.resolve("offline-models").resolve(model.sha256 + ".model")
        Thread({
            try {
                if (!ready && file.isFile && file.length() == model.size) handle = SpeakerEmbeddingNative.create(file.absolutePath, 1)
            } catch (_: LinkageError) {
                // An older library without the speaker functions.
            } finally { loading.set(false) }
        }, "appbot-dictation-speaker-load").start()
    }

    /** Mono 16 kHz speech to one voice vector; null while not loaded or for unusable audio. */
    @Synchronized fun embed(pcm: ShortArray): FloatArray? =
        if (ready) SpeakerEmbeddingNative.embed(handle, pcm, 0, pcm.size, 16_000) else null
}
