package kr.kivilab.appbot.ui

import java.util.concurrent.Executor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Live words from a recognizer that reads whole clips: the utterance so far is decoded again and again on [worker], and
 * [feed] only hands over the newest answer, so the frame worker never waits for the model. A slow phone gets fewer
 * updates, not a queue: after each decode it rests as long as that decode took, one second at most.
 */
internal class LiveWindowAsr(
    private val decode: (ShortArray, Int) -> List<StreamingAsr.Token>,
    private val worker: Executor,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : StreamingAsr {
    override val wholeClipWindow: Boolean get() = true
    private val lock = Object()
    private var pcm = ShortArray(RATE * 4)
    private var count = 0
    /** Utterance number: an answer that belongs to an earlier one is thrown away. */
    private var utterance = 0L
    /** Tokens of the part already cut off the front of [pcm], and how many samples that part had. */
    private var fixed = emptyList<StreamingAsr.Token>()
    private var cut = 0
    private var shown = emptyList<StreamingAsr.Token>()
    private var running = false
    private var reading = -1L // the utterance of the read that runs now
    private var read = 0
    private var nextAt = 0L
    private var failure: RuntimeException? = null
    // The model spells letters even into plain noise, so nothing is read before some frames stand out from the quietest one.
    private var quietest = Double.MAX_VALUE
    private val levels = ArrayList<Double>()

    override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> = synchronized(lock) {
        rethrow()
        if (this.pcm.size < this.count + count) this.pcm = this.pcm.copyOf(max(this.pcm.size * 2, this.count + count))
        pcm.copyInto(this.pcm, this.count, offset, offset + count)
        this.count += count
        if (levels.size < HEARD_CAP) {
            var sum = 0.0
            for (i in offset until offset + count) sum += pcm[i].toDouble() * pcm[i]
            val level = sqrt(sum / max(1, count))
            levels.add(level)
            quietest = minOf(quietest, level)
        }
        if (this.count >= FIRST && this.count - read >= STEP && nowMs() >= nextAt) start()
        shown
    }

    /** A read still running when its utterance ended: the caller moved on, so its words go to [tell]. */
    private class Late(val utterance: Long, val cut: Int, val fixed: List<StreamingAsr.Token>, val tell: (List<StreamingAsr.Token>) -> Unit)
    private var late: Late? = null

    /** True when the last [finish] had no read of the ended utterance still running. */
    private var lastFinishComplete = true
    override val finishComplete: Boolean get() = synchronized(lock) { lastFinishComplete }

    override fun finish(): List<StreamingAsr.Token> = finish {}

    /** One last read of the whole utterance, for at most [FINISH_MS]; the newest words are returned either way. A read of
     * this utterance that takes longer hands its words to [late] on [worker], so a slow phone does not lose them. */
    override fun finish(late: (List<StreamingAsr.Token>) -> Unit): List<StreamingAsr.Token> = synchronized(lock) {
        rethrow()
        val until = nowMs() + FINISH_MS
        while (read < count) {
            if (!running && !start()) break
            val left = until - nowMs()
            if (left <= 0) break
            lock.wait(left)
            rethrow()
        }
        if (running && reading == utterance) this.late = Late(utterance, cut, fixed, late)
        lastFinishComplete = !running
        shown
    }

    override fun reset() = synchronized(lock) {
        utterance++
        pcm.fill(0, 0, count)
        count = 0; cut = 0; read = 0
        nextAt = 0 // a slow read of one speaker never silences the next one
        fixed = emptyList(); shown = emptyList()
        failure = null
        lastFinishComplete = true
        quietest = Double.MAX_VALUE
        levels.clear()
    }

    /** False when nothing was started. Caller holds [lock]. */
    private fun start(): Boolean {
        if (running || levels.count { it >= max(quietest, 1.0) * STANDS_OUT } < HEARD) return false
        val clip = pcm.copyOf(count)
        val mine = utterance
        running = true
        reading = mine
        try {
            worker.execute { read(clip, mine) }
        } catch (e: RuntimeException) {
            running = false
            throw e
        }
        return true
    }

    private fun read(clip: ShortArray, mine: Long) {
        val began = nowMs()
        var tokens: List<StreamingAsr.Token>? = null
        var failed: RuntimeException? = null
        try { tokens = decode(clip, clip.size) } catch (e: RuntimeException) { failed = e }
        clip.fill(0)
        val tail = synchronized(lock) {
            running = false
            val asked = late?.takeIf { it.utterance == mine }
            if (asked != null) late = null
            if (mine == utterance) {
                val took = nowMs() - began
                nextAt = began + max(MIN_GAP_MS, took + minOf(took, MAX_REST_MS))
                failure = failed
                if (tokens != null) accept(tokens, clip.size)
            }
            lock.notifyAll()
            asked
        }
        // Outside the lock: the receiver has a lock of its own.
        if (tail != null && !tokens.isNullOrEmpty()) try {
            val said = marked(tokens, null)
            if (said.isNotEmpty()) tail.tell(tail.fixed + placed(said, tail.cut, tail.fixed))
        } catch (_: RuntimeException) {} // display only
    }

    /** Clip times moved to utterance times. The first token of a clip has no word mark, yet after a cut it does open a new word. */
    private fun placed(tokens: List<StreamingAsr.Token>, cut: Int, fixed: List<StreamingAsr.Token>) = tokens.mapIndexed { i, t ->
        StreamingAsr.Token(cut / RATE.toFloat() + t.startSeconds, if (i == 0 && fixed.isNotEmpty() && !opens(t)) " " + t.text else t.text)
    }

    /** The model ends every read with a sentence mark, also in the middle of a word. The last mark stays only after
     * [MARK_REST] seconds without a new syllable, or when the sentence is over ([seconds] null). Marks alone are no words. */
    private fun marked(tokens: List<StreamingAsr.Token>, seconds: Float?): List<StreamingAsr.Token> {
        val plain = tokens.map { t -> MARKS[t.text.trim()]?.let { StreamingAsr.Token(t.startSeconds, it) } ?: t }
        val word = plain.indexOfLast { it.text !in MARKS.values }
        if (word < 0) return emptyList()
        return if (seconds == null || seconds - plain[word].startSeconds >= MARK_REST) plain else plain.take(word + 1)
    }

    private fun accept(heard: List<StreamingAsr.Token>, samples: Int) {
        read = samples
        val tokens = marked(heard, samples / RATE.toFloat())
        if (tokens.isEmpty()) return // a blank answer never takes shown words away
        val here = placed(tokens, cut, fixed)
        shown = fixed + here
        if (samples < WINDOW) return
        // Keep the reads short: words older than the last KEPT samples are fixed and their sound is dropped.
        val limit = (samples - KEPT) / RATE.toFloat()
        val at = tokens.indices.lastOrNull { it > 0 && opens(tokens[it]) && tokens[it].startSeconds <= limit } ?: return
        val drop = ((tokens[at].startSeconds - EARLY_SECONDS) * RATE).toInt().coerceIn(0, samples)
        fixed = fixed + here.take(at)
        pcm.copyInto(pcm, 0, drop, count)
        pcm.fill(0, count - drop, count)
        count -= drop; cut += drop; read -= drop
    }

    private fun opens(t: StreamingAsr.Token) = t.text.startsWith(" ") || t.text.startsWith("\u2581")

    private fun rethrow() { failure?.let { failure = null; throw it } }

    companion object {
        private const val RATE = 16_000
        /** The first read needs this much sound: shorter clips gave letters that did not last. */
        const val FIRST = RATE * 6 / 10
        /** New sound needed before the next read. */
        const val STEP = RATE / 5
        const val MIN_GAP_MS = 300L
        /** Longest rest after a read, so one starved read cannot stop the words for long. */
        const val MAX_REST_MS = 1_000L
        const val FINISH_MS = 250L
        const val WINDOW = RATE * 8
        const val KEPT = RATE * 4
        private const val EARLY_SECONDS = 0.06f
        /** Just under the 640 ms of quiet that end a sentence. With 0.3 s, marks came up inside running speech. */
        const val MARK_REST = 0.6f
        /** Every mark the model writes, as it is shown. */
        private val MARKS = mapOf("." to ".", "," to ",", "?" to "?", "!" to "!",
            "\u3002" to ".", "\uff0c" to ",", "\u3001" to ",", "\uff1f" to "?", "\uff01" to "!")
        /** 6 dB over the quietest frame, for this many 20 ms frames. */
        private const val STANDS_OUT = 2.0
        const val HEARD = 15
        private const val HEARD_CAP = 900
    }
}
