package kr.kivilab.appbot.ui

import java.io.IOException
import java.nio.file.Path

/** CPU voice activity detector. Owned, reset and closed by the single capture worker. */
internal class OfflineSileroDetector private constructor(private var handle: Long) :
    BoundedOfflineUtterance.Detector {
    private val window = ShortArray(512)
    private var used = 0
    private var last = false
    override var probabilityUpdate: Float? = null
        private set

    override fun speech(frame: ShortArray): Boolean {
        check(handle != 0L && frame.size == 320)
        probabilityUpdate = null
        val take = minOf(frame.size, window.size - used)
        frame.copyInto(window, used, 0, take)
        used += take
        if (used == window.size) {
            try {
                val score = WhisperPcmBridge.probability(handle, window)
                check(score in 0f..1f)
                probabilityUpdate = score
                last = score >= 0.5f
            } finally {
                window.fill(0)
                used = 0
            }
            if (take < frame.size) frame.copyInto(window, 0, take)
            used = frame.size - take
        }
        return last
    }

    override fun reset() {
        window.fill(0)
        used = 0
        last = false
        probabilityUpdate = null
        if (handle != 0L) WhisperPcmBridge.resetVad(handle)
    }

    override fun close() {
        reset()
        val h = handle
        handle = 0
        if (h != 0L) WhisperPcmBridge.closeVad(h)
    }

    companion object {
        fun open(root: Path, model: OfflineWhisperSession.Model, authorized: () -> Boolean): OfflineSileroDetector? {
            if (!authorized()) return null
            return try {
                val path = OfflineWhisperSession.verifiedModelPath(root, model, authorized) ?: return null
                DictationNativeLibrary.load()
                if (!authorized()) return null
                val handle = WhisperPcmBridge.openVad(path.toString())
                if (handle == 0L) return null
                OfflineSileroDetector(handle).also {
                    if (!authorized()) { it.close(); return null }
                }
            } catch (_: IOException) { null }
            catch (_: LinkageError) { null }
        }
    }
}
