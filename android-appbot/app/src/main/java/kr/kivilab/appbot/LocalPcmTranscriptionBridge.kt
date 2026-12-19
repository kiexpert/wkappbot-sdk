package kr.kivilab.appbot

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated pull bridge for an explicitly opted-in, on-device speech session.
 * Its only audio allocation is one fixed PCM16 scratch frame. No Android capture, IO,
 * task scheduler, logging, network or media-file dependency is registered by this class.
 */
internal class LocalPcmTranscriptionBridge(
    private val reader: Reader,
    private val decoder: Decoder,
    private val publish: (Segment) -> Unit,
    private val decodeBudgetNanos: Long,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    init { require(decodeBudgetNanos > 0) }

    interface Reader : AutoCloseable {
        /**
         * Blocking read into borrowed PCM16 mono storage at [SAMPLE_RATE_HZ]. Return valid sample
         * count, or [END_OF_INPUT]. Reader must not retain the array. Zero or any other negative
         * status is a capture failure, not a reason to spin or silently restart.
         */
        fun readInto(samples: ShortArray): Int

        /** Thread-safe, non-blocking request to immediately unblock the capture read. */
        fun cancelRead()
    }

    interface Decoder : AutoCloseable {
        /**
         * Consume exactly sampleCount samples before returning. Do not retain the borrowed PCM
         * array, persist audio, or send audio/text out of process. Dispose native stream state
         * from close(). A null return means there is no changed text to publish.
         */
        fun accept(samples: ShortArray, sampleCount: Int, sampleRateHz: Int): Segment?
    }

    data class Segment(val sequence: Long, val text: String, val isFinal: Boolean) {
        override fun toString() = "Segment(sequence=$sequence, isFinal=$isFinal, text=<redacted>)"
    }

    enum class End { STOPPED, END_OF_INPUT, CAPTURE_FAILED, DECODER_FAILED, SLOW_DECODER, OUTPUT_FAILED }
    data class Result(val end: End, val resourcesReleased: Boolean)

    private val started = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)

    /**
     * Called by the owner's stop/permission lifecycle, not by remote tooling. The OS adapter must
     * immediately stop microphone capture inside cancelRead; it need not wait for the decoder.
     * Invalidate the text controller's session before this call to reject already-in-flight output.
     */
    fun requestStop() {
        if (!finished.get() && stopRequested.compareAndSet(false, true)) {
            // A platform adapter must signal an unblock and tolerate a simultaneous cleanup.
            // Do not log the error: exceptions can contain driver metadata or recognition text.
            try { reader.cancelRead() } catch (_: Exception) {}
        }
    }

    /** Run on one service worker, once. Producer pulls only after prior decoding/output completes. */
    fun run(): Result {
        check(started.compareAndSet(false, true)) { "The PCM bridge is single-use." }
        val frame = ShortArray(FRAME_SAMPLES)
        var released: Boolean
        val end = try {
            loop(frame)
        } finally {
            frame.fill(0)
            // Release capture before decoder resources, including when read or inference throws.
            val readerReleased = closeSafely(reader)
            val decoderReleased = closeSafely(decoder)
            released = readerReleased && decoderReleased
            finished.set(true)
        }
        return Result(end, released)
    }

    private fun loop(frame: ShortArray): End {
        while (!stopRequested.get()) {
            val count = try {
                reader.readInto(frame)
            } catch (_: Exception) {
                return if (stopRequested.get()) End.STOPPED else End.CAPTURE_FAILED
            }
            if (stopRequested.get()) return End.STOPPED
            if (count == END_OF_INPUT) return End.END_OF_INPUT
            if (count !in 1..frame.size) return End.CAPTURE_FAILED

            val decodeStarted = clockNanos()
            val result = try {
                decoder.accept(frame, count, SAMPLE_RATE_HZ)
            } catch (_: Exception) {
                return if (stopRequested.get()) End.STOPPED else End.DECODER_FAILED
            } finally {
                frame.fill(0)
            }
            if (stopRequested.get()) return End.STOPPED
            if (clockNanos() - decodeStarted > decodeBudgetNanos) return End.SLOW_DECODER
            if (result != null) {
                try { publish(result) } catch (_: Exception) {
                    return if (stopRequested.get()) End.STOPPED else End.OUTPUT_FAILED
                }
            }
        }
        return End.STOPPED
    }

    private fun closeSafely(resource: AutoCloseable): Boolean =
        try { resource.close(); true } catch (_: Exception) { false }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_SAMPLES = 320 // 20 ms mono PCM16; never enqueue raw buffers.
        const val END_OF_INPUT = -1
    }
}
