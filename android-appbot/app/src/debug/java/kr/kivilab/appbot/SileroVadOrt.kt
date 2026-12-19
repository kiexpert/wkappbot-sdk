package kr.kivilab.appbot

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest

/** Unwired CPU endpoint detection. Not a recorder, recognizer, or speaker/meeting classifier. */
internal class SileroVadEpoch(private val runner: Runner) : AutoCloseable {
    interface Runner : AutoCloseable {
        // Samples are owned by this caller; runner must not retain or log them.
        fun probability(pcm512: FloatArray): Float
        fun reset()
    }

    enum class Edge { SPEECH_STARTED, SPEECH_ENDED }
    data class Decision(val epoch: Long, val edge: Edge, val observedAtSampleExclusive: Long)
    private val frame = FloatArray(512)
    private var filled = 0
    private var lastEpoch = 0L
    private var activeEpoch: Long? = null
    private var nextSample = 0L
    private var closed = false
    private var inSpeech = false
    private var streak = 0

    @Synchronized fun beginEpoch(epoch: Long, firstSample: Long = 0L) {
        check(!closed)
        require(epoch > lastEpoch && firstSample >= 0L)
        wipe()
        lastEpoch = epoch
        activeEpoch = epoch
        nextSample = firstSample
    }

    /** For a gap, route change or worker overrun, fail closed and require a new owner-approved epoch. */
    @Synchronized fun accept(epoch: Long, firstSample: Long, pcm: ShortArray): List<Decision> {
        check(!closed)
        if (epoch != activeEpoch) return emptyList()
        if (firstSample != nextSample || pcm.size > 16_000 ||
            firstSample > Long.MAX_VALUE - pcm.size.toLong()
        ) {
            wipe()
            error("Discontinuous or oversize VAD input; new epoch required")
        }
        val decisions = mutableListOf<Decision>()
        try {
            for (sample in pcm) {
                frame[filled++] = sample / 32768f
                nextSample++
                if (filled != frame.size) continue
                val p = runner.probability(frame)
                check(p.isFinite() && p in 0f..1f) { "Invalid VAD output" }
                filled = 0
                frame.fill(0f)
                if (!inSpeech) {
                    streak = if (p >= .50f) streak + 1 else 0
                    if (streak == 2) {
                        decisions += Decision(epoch, Edge.SPEECH_STARTED, nextSample)
                        inSpeech = true
                        streak = 0
                    }
                } else {
                    streak = if (p < .35f) streak + 1 else 0
                    if (streak == 7) {
                        decisions += Decision(epoch, Edge.SPEECH_ENDED, nextSample)
                        inSpeech = false
                        streak = 0
                    }
                }
            }
        } catch (e: Exception) {
            wipe()
            throw e
        }
        return decisions
    }

    @Synchronized fun endEpoch(epoch: Long) {
        if (!closed && epoch == activeEpoch) wipe()
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try { wipe() } finally { runner.close() }
    }

    private fun wipe() {
        activeEpoch = null
        nextSample = 0
        frame.fill(0f)
        filled = 0
        inSpeech = false
        streak = 0
        runner.reset()
    }
}

/**
 * Exact Silero v6.3 (16 kHz) CPU graph using official onnxruntime-android:1.23.2.
 * Only accept pinned immutable bundled asset bytes. No network, Android permissions or runtime loader paths.
 */
internal class SileroVadOrt private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
) : SileroVadEpoch.Runner {
    private val input = FloatArray(576)
    private val state = FloatArray(256)
    private val rate = longArrayOf(16_000L)
    private var closed = false

    override fun probability(pcm512: FloatArray): Float {
        check(!closed)
        require(pcm512.size == 512)
        pcm512.copyInto(input, destinationOffset = 64)
        try {
            OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), longArrayOf(1, 576)).use { waveform ->
                OnnxTensor.createTensor(environment, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { memory ->
                    OnnxTensor.createTensor(environment, LongBuffer.wrap(rate), longArrayOf()).use { sr ->
                        session.run(mapOf("input" to waveform, "state" to memory, "sr" to sr)).use { outputs ->
                            val p = (outputs.get(0) as OnnxTensor).floatBuffer
                            val next = (outputs.get(1) as OnnxTensor).floatBuffer
                            check(p.remaining() == 1 && next.remaining() == state.size) { "Unexpected VAD output shape" }
                            next.get(state)
                            pcm512.copyInto(input, destinationOffset = 0, startIndex = 448)
                            return p.get()
                        }
                    }
                }
            }
        } finally { input.fill(0f, 64) }
    }

    override fun reset() {
        input.fill(0f)
        state.fill(0f)
    }

    override fun close() {
        if (closed) return
        closed = true
        reset()
        session.close()
    }

    companion object {
        const val MODEL_SHA256 = "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31"

        fun fromBundledAsset(contents: ByteArray): SileroVadOrt {
            require(contents.size in 1..(4 * 1024 * 1024)) { "Unexpected VAD model size" }
            // Own the exact bytes that are hashed and passed to ORT even if the caller mutates its copy.
            val snapshot = contents.copyOf()
            val digest = MessageDigest.getInstance("SHA-256").digest(snapshot)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(digest == MODEL_SHA256) { "Unexpected VAD model digest" }
            val env = OrtEnvironment.getEnvironment()
            val model = OrtSession.SessionOptions().use {
                // CPU default only, sequential two-state predictor, no NNAPI or network path.
                it.setIntraOpNumThreads(1)
                it.setInterOpNumThreads(1)
                env.createSession(snapshot, it)
            }
            try {
                check(model.inputNames == setOf("input", "state", "sr") && model.outputNames.size == 2) {
                    "Unexpected VAD graph interface"
                }
                return SileroVadOrt(env, model)
            } catch (e: Exception) {
                model.close()
                throw e
            }
        }
    }
}
