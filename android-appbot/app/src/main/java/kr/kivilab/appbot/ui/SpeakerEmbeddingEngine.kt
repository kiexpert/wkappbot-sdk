package kr.kivilab.appbot.ui

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/** The on-device voice measure behind the speaker lines. Present only when its library is packaged AND its pinned file was
 * downloaded and verified; otherwise the live rows stay as they are without speakers. One per app process. */
internal object SpeakerEmbeddingEngine {
    @Volatile private var handle = 0L
    private val loading = AtomicBoolean()
    private val integrity = StreamModelIntegrity()

    /** File verification only; caller must be off-main. [ready] is actual native creation. */
    fun verifiedFiles(context: Context): StreamModelIntegrity.FilesState = integrity.filesState(
        context.noBackupFilesDir.toPath().resolve("offline-models"), listOf(DictationCanaryModels.speaker.first))

    val ready: Boolean get() = handle != 0L

    fun load(context: Context) {
        if (ready || !loading.compareAndSet(false, true)) return
        if (ready) { loading.set(false); return }
        val model = DictationCanaryModels.speaker.first
        val root = context.applicationContext.noBackupFilesDir.toPath().resolve("offline-models")
        Thread({
            try {
                if (ready || !DictationStreamEngine.packaged) return@Thread
                val verified = integrity.createVerified(root, listOf(model),
                    create = { files -> SpeakerEmbeddingNative.create(files.single().toAbsolutePath().toString(), 1) },
                    discard = { if (it != 0L) SpeakerEmbeddingNative.destroy(it) })
                if (verified != null && verified != 0L) handle = verified
            } catch (_: RuntimeException) { /* Keep the existing anonymous live rows. */ }
            catch (_: LinkageError) {
                // An older library without the speaker functions.
            } finally { loading.set(false) }
        }, "appbot-dictation-speaker-load").start()
    }

    /** Mono 16 kHz speech to one voice vector; null while not loaded or for unusable audio. */
    @Synchronized fun embed(pcm: ShortArray): FloatArray? =
        if (ready) SpeakerEmbeddingNative.embed(handle, pcm, 0, pcm.size, 16_000) else null
}
