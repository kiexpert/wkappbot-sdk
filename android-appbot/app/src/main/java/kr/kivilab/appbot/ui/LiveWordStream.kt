package kr.kivilab.appbot.ui

/** A logical capture-channel lane (channel 0 = left, 1 = right), never a measured position or a speaker identity. */
internal enum class LiveWordLane { LEFT, CENTER, RIGHT }

/** One word of the live row. [stable] words are no longer expected to change; the tail may be rewritten.
 * [positioned] is true only when verified stereo frames backed [lane]; false means no position is known (mono). */
internal data class LiveWord(val text: String, val stable: Boolean, val lane: LiveWordLane = LiveWordLane.CENTER,
    val positioned: Boolean = false)

/** Summed sample energy of the two verified capture channels over some span. Adding spans weights them by loudness,
 * so a pause inside or after a word does not pull its lane to the centre. */
internal data class ChannelEnergy(val first: Double, val second: Double) {
    operator fun plus(other: ChannelEnergy) = ChannelEnergy(first + other.first, second + other.second)
    fun scaled(share: Double) = ChannelEnergy(first * share, second * share)
    /** dB of channel 0 over channel 1; null when both are silent. */
    fun balanceDb(): Float? =
        if (first + second <= 0.0) null else (10.0 * kotlin.math.log10((first + 1.0) / (second + 1.0))).toFloat()

    companion object {
        fun of(interleaved: ShortArray, count: Int): ChannelEnergy {
            var a = 0.0
            var b = 0.0
            var i = 0
            while (i + 1 < count) {
                a += interleaved[i].toDouble() * interleaved[i]
                b += interleaved[i + 1].toDouble() * interleaved[i + 1]
                i += 2
            }
            return ChannelEnergy(a, b)
        }
    }
}

/** The streaming recognizer seam: [feed] takes 16 kHz mono and returns every token of the current utterance with its start time. */
internal interface StreamingAsr {
    data class Token(val startSeconds: Float, val text: String)
    fun feed(pcm: ShortArray, offset: Int, count: Int): List<Token>
    fun reset()
}

/**
 * Words appearing while an utterance is spoken. Presentation only: the endpoint decode still produces the saved text, and these
 * words never reach the archive or the IME.
 */
internal interface LiveWordStream {
    /** Called at the first frame of an utterance. False = no streaming engine; the caller keeps its own preview for this utterance. */
    fun begin(): Boolean
    /** One 20 ms frame. [energy] is the two verified channels' energy, null without verified stereo. Null = nothing changed. */
    fun frame(pcm: ShortArray, offset: Int, count: Int, energy: ChannelEnergy?): OfflineDictationPipeline.Observation.Partial?
    /** True after a failure in this utterance: the caller falls back to its own preview. */
    val failed: Boolean
    fun reset()
}

internal object StereoLaneClassifier {
    /** Level difference needed to leave the centre lane. */
    const val SIDE_DB = 3f

    fun lane(balancesDb: List<Float>): LiveWordLane {
        if (balancesDb.isEmpty()) return LiveWordLane.CENTER
        val mean = balancesDb.sum() / balancesDb.size
        return when {
            mean >= SIDE_DB -> LiveWordLane.LEFT
            mean <= -SIDE_DB -> LiveWordLane.RIGHT
            else -> LiveWordLane.CENTER
        }
    }

    /** dB of channel 0 over channel 1 for interleaved stereo; null when both are silent. */
    fun balanceDb(interleaved: ShortArray, count: Int): Float? = ChannelEnergy.of(interleaved, count).balanceDb()
}

/** Turns successive token lists into words: a stable prefix that matched the previous update, and a tentative tail. */
internal class LiveWordDeltaReducer {
    private var previous = emptyList<String>()
    private var shown = emptyList<LiveWord>()

    /** [balanceAt] gives the channel balances of the 20 ms frames [from, to). Null = no visible change. */
    fun update(tokens: List<StreamingAsr.Token>, framesHeard: Int, balanceAt: (Int, Int) -> List<Float>): List<LiveWord>? {
        val words = words(tokens)
        if (words.isEmpty()) return null
        val texts = words.map { it.text }
        var same = 0
        while (same < texts.size - 1 && same < previous.size && texts[same] == previous[same]) same++
        previous = texts
        val next = words.mapIndexed { i, (start, last, text) ->
            val from = frameOf(start).coerceIn(0, framesHeard)
            // A word's own sound ends shortly after its last token: a pause, or the next speaker, is not part of it.
            val end = minOf(frameOf(last) + WORD_TAIL_FRAMES,
                words.getOrNull(i + 1)?.let { frameOf(it.start) } ?: framesHeard)
            val to = end.coerceIn(from, framesHeard)
            val heard = balanceAt(from, maxOf(to, minOf(from + 1, framesHeard)))
            LiveWord(text, i < same, StereoLaneClassifier.lane(heard), heard.isNotEmpty())
        }
        if (next == shown) return null
        shown = next
        return next
    }

    fun reset() { previous = emptyList(); shown = emptyList() }

    private fun frameOf(seconds: Float) = (seconds * 50).toInt()

    private data class Word(val start: Float, val last: Float, val text: String)

    /** A token starting with a space or the BPE word mark opens a new word. */
    private fun words(tokens: List<StreamingAsr.Token>): List<Word> {
        val out = ArrayList<Word>()
        var open = false
        for (t in tokens) {
            val starts = t.text.startsWith(" ") || t.text.startsWith("▁")
            val body = t.text.trimStart(' ', '▁')
            if (starts) open = false
            if (body.isEmpty()) continue
            if (!open) out.add(Word(t.startSeconds, t.startSeconds, body))
            else out[out.lastIndex] = out.last().let { Word(it.start, t.startSeconds, it.text + body) }
            open = true
        }
        return out
    }

    private companion object { const val WORD_TAIL_FRAMES = 8 }
}

/** [LiveWordStream] over a [StreamingAsr] that may still be loading (or absent): [engine] is asked at each utterance start. */
internal class StreamingLiveWords(private val engine: () -> StreamingAsr?) : LiveWordStream {
    private var active: StreamingAsr? = null
    private val reducer = LiveWordDeltaReducer()
    private val energies = ArrayList<ChannelEnergy?>()
    override var failed = false
        private set

    override fun begin(): Boolean {
        reset()
        active = engine()
        return active != null
    }

    override fun frame(pcm: ShortArray, offset: Int, count: Int, energy: ChannelEnergy?): OfflineDictationPipeline.Observation.Partial? {
        val asr = active ?: return null
        energies.add(energy)
        return try {
            val words = reducer.update(asr.feed(pcm, offset, count), energies.size) { from, to ->
                // One value for the whole span, weighted by energy.
                listOfNotNull(heard(from, to)?.balanceDb())
            } ?: return null
            OfflineDictationPipeline.Observation.Partial(words.joinToString(" ") { it.text }, words)
        } catch (_: RuntimeException) {
            failed = true
            release()
            null
        }
    }

    /** The recognizer can time a word just after its sound ended: a near-silent span looks back to that sound. */
    private fun heard(from: Int, to: Int): ChannelEnergy? {
        val own = energies.subList(from, to).filterNotNull()
        val earlier = energies.subList(maxOf(0, from - LOOK_BACK_FRAMES), from).filterNotNull()
        val loudest = earlier.maxOfOrNull { it.first + it.second } ?: 0.0
        val silent = own.isNotEmpty() && own.sumOf { it.first + it.second } / own.size < loudest * SILENT_SHARE
        return (if (silent) earlier + own else own).reduceOrNull(ChannelEnergy::plus)
    }

    override fun reset() {
        release()
        failed = false
        energies.clear()
        reducer.reset()
    }

    private fun release() {
        try { active?.reset() } catch (_: RuntimeException) { failed = true }
        active = null
    }

    private companion object {
        const val LOOK_BACK_FRAMES = 25 // half a second
        const val SILENT_SHARE = 1.0 / 16 // 12 dB under the loudest frame just before
    }
}
