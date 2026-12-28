package kr.kivilab.appbot.ui

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Causal level lift in front of the streaming recognizer. It follows the loudest recent 20 ms frame and lifts quiet
 * speech toward [TARGET] RMS, never by more than [MAX_GAIN] and never into clipping. The caller's PCM is never written:
 * the lifted samples go to one reused buffer, so the endpoint decoder, the voice detector and the speaker model keep
 * the original samples. The gain carries across the utterances of one capture; a new instance is made per capture.
 */
internal class LiveLevelLift {
    private var level = 0.0
    private var gain = 1.0
    private var buffer = ShortArray(0)
    // Input energy of the current utterance, for the status report only.
    private var squares = 0.0
    private var samples = 0L

    /** Starts the energy count of a new utterance; the gain is kept. */
    fun beginUtterance() {
        squares = 0.0
        samples = 0
    }

    /**
     * Lifts [count] samples of [pcm] from [offset]. The returned buffer is reused: its first [count] entries are valid
     * until the next call. An empty frame returns an empty buffer.
     */
    fun frame(pcm: ShortArray, offset: Int, count: Int): ShortArray {
        if (count <= 0) return buffer
        if (buffer.size < count) buffer = ShortArray(count)
        var sum = 0.0
        var peak = 1
        for (i in offset until offset + count) {
            val x = pcm[i].toInt()
            sum += x.toDouble() * x
            peak = max(peak, abs(x))
        }
        squares += sum
        samples += count
        val rms = sqrt(sum / count) / FULL_SCALE
        level = max(rms, level * FALL)
        var want = min(MAX_GAIN, max(1.0, TARGET / max(level, 1e-6)))
        want = min(want, max(1.0, 0.95 * Short.MAX_VALUE / peak))
        for (i in 0 until count) {
            var g = gain + (want - gain) * (i + 1) / count
            // Per-sample cap: a ramp that starts from a high gain must not clip on a loud sample.
            g = min(g, max(1.0, Short.MAX_VALUE.toDouble() / max(1, abs(pcm[offset + i].toInt()))))
            buffer[i] = (pcm[offset + i] * g).roundToLong().coerceIn(-32768L, 32767L).toInt().toShort()
        }
        gain = want
        return buffer
    }

    /** Gain of the last frame in dB, whole number; null before the first frame. */
    fun liftDb(): Int? = if (samples == 0L) null else (20 * log10(gain)).roundToLong().toInt()

    /** Mean input level of the current utterance in dBFS, whole number; null before the first sample. */
    fun inputDbfs(): Int? {
        if (samples == 0L) return null
        val meanSquare = squares / samples / (FULL_SCALE * FULL_SCALE)
        return (10 * log10(max(meanSquare, 1e-12))).roundToLong().toInt()
    }

    companion object {
        const val TARGET = 0.10
        const val MAX_GAIN = 200.0
        /** Per 20 ms frame: the level falls to 99.5 percent of its old value when the input goes quiet. */
        const val FALL = 0.995
        private const val FULL_SCALE = 32768.0
    }
}
