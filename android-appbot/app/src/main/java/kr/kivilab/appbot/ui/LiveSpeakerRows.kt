package kr.kivilab.appbot.ui

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * Gives voice embeddings anonymous numbers, 1 and up, in the order the voices first spoke. Each voice keeps the sum of its
 * unit-length embeddings. Memory only: never stored, logged or matched to a person. One thread.
 */
internal class LiveSpeakerTurns(private val joinThreshold: Float, private val maxSpeakers: Int = 6) {
    private val sums = ArrayList<FloatArray>()

    /** The number this voice would get, without learning from it. Null: unusable, or no number is left. */
    fun peek(embedding: FloatArray, threshold: Float = joinThreshold): Int? {
        val voice = unit(embedding) ?: return null
        val best = sums.indices.maxByOrNull { cosine(sums[it], voice) }
        return when {
            best != null && cosine(sums[best], voice) >= threshold -> best + 1
            sums.size < maxSpeakers -> sums.size + 1
            else -> null
        }
    }

    /** The number of this finished turn; the voice is learned. */
    fun assign(embedding: FloatArray): Int? {
        val number = peek(embedding) ?: return null
        val voice = unit(embedding) ?: return null
        val known = sums.getOrNull(number - 1)
        if (known == null) sums.add(voice) else for (i in known.indices) known[i] += voice[i]
        return number
    }

    fun reset() {
        sums.forEach { it.fill(0f) }
        sums.clear()
    }

    /** Every turn weighs the same: a loud one must not pull the voice's direction. */
    private fun unit(v: FloatArray): FloatArray? {
        val norm = sqrt(v.sumOf { it.toDouble() * it })
        return if (norm > 0 && norm.isFinite()) FloatArray(v.size) { (v[it] / norm).toFloat() } else null
    }

    private fun cosine(sum: FloatArray, unit: FloatArray): Double {
        if (sum.size != unit.size) return Double.NEGATIVE_INFINITY
        val dot = sum.indices.sumOf { sum[it].toDouble() * unit[it] }
        val norm = sqrt(sum.sumOf { it.toDouble() * it })
        return if (norm > 0) dot / norm else Double.NEGATIVE_INFINITY
    }
}

/**
 * Which anonymous speaker said each on-screen utterance. [voice] hands over a private copy of the speech, which is measured on
 * this class's own thread (the capture worker never waits) and then zeroed. A number may appear while the utterance is still
 * spoken and be corrected when it ends.
 */
internal class LiveUtteranceSpeakers(
    joinThreshold: Float = JOIN,
    private val previewThreshold: Float = PREVIEW,
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "appbot-dictation-speaker") },
    private val embed: (ShortArray) -> FloatArray?,
) : AutoCloseable {
    private val turns = LiveSpeakerTurns(joinThreshold)
    private val waiting = AtomicInteger()
    @Volatile private var named = emptyMap<Long, Int>()
    @Volatile private var confirmed = emptyMap<Long, Int>()
    @Volatile private var closed = false

    fun of(utterance: Long): Int? = named[utterance]
    // Only finished assignment, never an in-progress peek. Still anonymous and session-local.
    fun confirmedOf(utterance: Long): Int? = if (closed) null else confirmed[utterance]

    fun voice(utterance: Long, pcm: ShortArray, ended: Boolean) {
        // A preview is worth nothing late; a finished turn may queue, within a bound.
        if (closed || waiting.get() >= (if (ended) MAX_WAITING else 1)) return pcm.fill(0)
        waiting.incrementAndGet()
        try {
            worker.execute {
                try {
                    if (!closed) embed(pcm)?.let { voice ->
                        val number = if (ended) turns.assign(voice) else turns.peek(voice, previewThreshold)
                        voice.fill(0f)
                        if (number != null && !closed) {
                            named = (named + (utterance to number)).entries
                                .sortedBy { it.key }.takeLast(MAX_NAMED).associate { it.key to it.value }
                            if (ended) confirmed = (confirmed + (utterance to number)).entries
                                .sortedBy { it.key }.takeLast(MAX_NAMED).associate { it.key to it.value }
                        }
                    }
                } catch (_: RuntimeException) {
                    // The words stay on the line of voices not told apart yet.
                } finally {
                    pcm.fill(0)
                    waiting.decrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
            pcm.fill(0)
            waiting.decrementAndGet()
        }
    }

    /** Safe to call twice. Queued speech is zeroed by its own task, then every voice is forgotten. */
    override fun close() {
        closed = true
        named = emptyMap()
        confirmed = emptyMap()
        try { worker.execute { turns.reset() } } catch (_: RejectedExecutionException) { return }
        worker.shutdown()
    }

    companion object {
        /** Measured on held-out Korean speakers, turns of 1.5 to 8 seconds, clean and at 10 dB noise. */
        const val JOIN = .45f
        const val PREVIEW = .40f
        /** 20 ms frames with speech needed before a voice is measured, and for the second look: 1.5 s and 3 s. */
        const val FIRST_FRAMES = 75
        const val SECOND_FRAMES = 150
        private const val MAX_WAITING = 8
        private const val MAX_NAMED = 256
    }
}

/** One row per speaker holding every word of that speaker's utterances still on screen, in spoken order. */
internal object LiveSpeakerRows {
    fun label(speaker: Int?): String = if (speaker == null) "화자 확인 중" else "화자 $speaker"

    /** [rows] are single utterances in spoken order. Speakers keep the order of their numbers, so a line never jumps when another
     * line's sentence is saved; voices not told apart yet share the last line. */
    fun merge(rows: List<DictationLiveRows.Row>, speakerOf: (Long) -> Int?): List<DictationLiveRows.Row> = rows
        .groupBy { row -> row.utteranceOrdinal?.let(speakerOf) }
        .toSortedMap(compareBy { it ?: Int.MAX_VALUE })
        .map { (speaker, own) ->
            // The input channel is not a speaker: a speaker's words are one line, not one per channel.
            val words = own.flatMap(::words).map { it.copy(lane = LiveWordLane.CENTER) }
            val text = words.joinToString(" ") { it.text }
            val split = words.takeWhile { it.stable }.joinToString(" ") { it.text }.length
            DictationLiveRows.Row("speaker-${speaker ?: "pending"}",
                LocalCaptionPreview.View(text.substring(0, split), text.substring(split), words),
                own.lastOrNull { it.progress != null }?.progress, DictationLiveRows.SourceState.ACTIVE,
                speakerLabel = label(speaker), utteranceOrdinal = own.last().utteranceOrdinal)
        }

    /** The Whisper preview has text without words; it becomes one word so nothing recognized is left out. */
    private fun words(row: DictationLiveRows.Row): List<LiveWord> = row.view.words.ifEmpty {
        val text = (row.view.stable + row.view.tentative).trim()
        if (text.isEmpty()) emptyList() else listOf(LiveWord(text, false, utterance = row.utteranceOrdinal ?: 0))
    }
}
