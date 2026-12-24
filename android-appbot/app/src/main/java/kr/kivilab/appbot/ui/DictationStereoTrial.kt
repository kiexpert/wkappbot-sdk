package kr.kivilab.appbot.ui

import java.util.concurrent.atomic.AtomicBoolean

/** A visible owner's one-shot choice for a future authorized capture, never a start command.
 * The current recorder is not touched; a process restart drops this experimental choice. */
internal class DictationStereoTrial {
    private val armed = AtomicBoolean(false)
    fun pending() = armed.get()
    fun setPending(enabled: Boolean) { armed.set(enabled) }
    fun take() = armed.getAndSet(false)
    enum class Mode { MONO, TRYING, VERIFIED_STEREO, FALLBACK_MONO, FALLBACK_UNAVAILABLE, FALLBACK_FORMAT, FALLBACK_MAPPING, FALLBACK_SILENCED, FALLBACK_CHANGED }
    companion object { val current = DictationStereoTrial() }
}
