package kr.kivilab.appbot.ui

/** A logical capture-channel lane (channel 0 = left, 1 = right), never a measured position or a speaker identity. */
internal enum class LiveWordLane { LEFT, CENTER, RIGHT }

/** One word of the live row. [stable] words are no longer expected to change; the tail may be rewritten. */
internal data class LiveWord(val text: String, val stable: Boolean, val lane: LiveWordLane = LiveWordLane.CENTER,
    /** The on-screen utterance ordinal, so a later decision can move a whole utterance; 0 until a row has one. */
    val utterance: Long = 0,
    /** Start within its utterance, from the recognizer's token time. */
    val startSeconds: Float = 0f)

/** The streaming recognizer seam: [feed] takes 16 kHz mono and returns every token of the current utterance with its start time. */
internal interface StreamingAsr {
    data class Token(val startSeconds: Float, val text: String)
    /** True for the whole-clip window recognizer (SenseVoice), an engine other than Whisper. */
    val wholeClipWindow: Boolean get() = false
    /** False when the last [finish] returned before a read of the ended utterance completed (its words come late). */
    val finishComplete: Boolean get() = true
    fun feed(pcm: ShortArray, offset: Int, count: Int): List<Token>
    /** End of the utterance: every token once the model's look-ahead is flushed. No [feed] again before [reset]. */
    fun finish(): List<Token> = emptyList()
    /** The same; words that are ready only after this returned go to [late], once, on another thread. */
    fun finish(late: (List<Token>) -> Unit): List<Token> = finish()
    fun reset()
}

/**
 * Words appearing while an utterance is spoken. Presentation only: the endpoint decode still produces the saved text, and these
 * words never reach the archive or the IME.
 */
internal interface LiveWordStream {
    /** True when this utterance's words come from the whole-clip window recognizer (SenseVoice), an engine other than Whisper. */
    val wholeClipWindow: Boolean get() = false
    /** False when [finish] timed out before the last read of this utterance completed: its text may be a cut prefix. */
    val tailComplete: Boolean get() = true
    /** Called at the first frame of an utterance. False = no streaming engine; the caller keeps its own preview for this utterance. */
    fun begin(): Boolean
    /** One 20 ms frame. [balanceDb] is channel 0 over channel 1 in dB, null for mono. Null = nothing changed. */
    fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial?
    /** The utterance ended: the words that only now became readable. Null = nothing changed. */
    fun finish(): OfflineDictationPipeline.Observation.Partial? = null
    /** The same; all words of the utterance go to [late], once and on another thread, when the last read outlasts this call. */
    fun finish(late: (OfflineDictationPipeline.Observation.Partial) -> Unit): OfflineDictationPipeline.Observation.Partial? = finish()
    /** True after a failure in this utterance: the caller falls back to its own preview. */
    val failed: Boolean
    /** Input level and lift of the utterance, for the status report only; null when this stream has none. */
    val levels: LiftReadout? get() = null
    fun reset()
}

/** Whole-number dBFS of the utterance input and dB of the lift applied to it; null where not measured. */
internal data class LiftReadout(val inputDbfs: Int?, val liftDb: Int?)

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
    fun balanceDb(interleaved: ShortArray, count: Int): Float? {
        var a = 0.0
        var b = 0.0
        var i = 0
        while (i + 1 < count) {
            a += interleaved[i].toDouble() * interleaved[i]
            b += interleaved[i + 1].toDouble() * interleaved[i + 1]
            i += 2
        }
        if (a + b <= 0.0) return null
        return (10.0 * kotlin.math.log10((a + 1.0) / (b + 1.0))).toFloat()
    }
}

/** Turns successive token lists into words: a stable prefix that matched the previous update, and a tentative tail. */
internal class LiveWordDeltaReducer {
    private var previous = emptyList<String>()
    private var shown = emptyList<LiveWord>()

    /** [balanceAt] gives the channel balances of the 20 ms frames [from, to). Null = no visible change. */
    fun update(tokens: List<StreamingAsr.Token>, framesHeard: Int, balanceAt: (Int, Int) -> List<Float>): List<LiveWord>? {
        val words = words(tokens)
        if (words.isEmpty()) return null
        val texts = words.map { it.second }
        // A shorter list that only repeats the words already shown is a duplicate/partial revision of this utterance:
        // keep [shown] and [previous] as they are instead of demoting their stable prefix back to tentative.
        if (texts.size < previous.size && previous.subList(0, texts.size) == texts) return null
        var same = 0
        while (same < texts.size - 1 && same < previous.size && texts[same] == previous[same]) same++
        previous = texts
        val next = words.mapIndexed { i, (start, text) ->
            val from = frameOf(start).coerceIn(0, framesHeard)
            val to = (words.getOrNull(i + 1)?.let { frameOf(it.first) } ?: framesHeard).coerceIn(from, framesHeard)
            LiveWord(text, i < same, StereoLaneClassifier.lane(balanceAt(from, maxOf(to, minOf(from + 1, framesHeard)))),
                startSeconds = start)
        }
        if (next == shown) return null
        shown = next
        return next
    }

    fun reset() { previous = emptyList(); shown = emptyList() }

    private fun frameOf(seconds: Float) = (seconds * 50).toInt()

    /** A token starting with a space or the BPE word mark opens a new word. */
    private fun words(tokens: List<StreamingAsr.Token>): List<Pair<Float, String>> {
        val out = ArrayList<Pair<Float, StringBuilder>>()
        var open = false
        for (t in tokens) {
            val starts = t.text.startsWith(" ") || t.text.startsWith("▁")
            val body = t.text.trimStart(' ', '▁')
            if (starts) open = false
            if (body.isEmpty()) continue
            if (!open) out.add(t.startSeconds to StringBuilder())
            out.last().second.append(body)
            open = true
        }
        return out.map { it.first to it.second.toString() }
    }
}

/** [LiveWordStream] over a [StreamingAsr] that may still be loading (or absent): [engine] is asked at each utterance start. */
internal class StreamingLiveWords(
    private val diagnostics: StreamRecognitionDiagnostics? = null,
    private val engine: () -> StreamingAsr?,
) : LiveWordStream {
    private var active: StreamingAsr? = null
    private val reducer = LiveWordDeltaReducer()
    private val balances = ArrayList<Float?>()
    // One per capture: the gain carries across utterances and this object is dropped when the capture stops.
    private val lift = LiveLevelLift()
    override var failed = false
        private set
    override val levels: LiftReadout get() = LiftReadout(lift.inputDbfs(), lift.liftDb())
    override val wholeClipWindow: Boolean get() = active?.wholeClipWindow == true
    private var complete = true
    override val tailComplete: Boolean get() = complete

    override fun begin(): Boolean {
        reset()
        lift.beginUtterance()
        val mark = diagnostics?.mark()
        active = engine()
        return (active != null).also { diagnostics?.begin(mark, it) }
    }

    override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
        val asr = active ?: return null
        balances.add(balanceDb)
        // The lift copies into its own buffer; the caller's PCM stays untouched for the endpoint and voice paths.
        val lifted = lift.frame(pcm, offset, count)
        return guarded {
            show(if (diagnostics == null) asr.feed(lifted, 0, count)
                else diagnostics.tokens(count, finish = false) { asr.feed(lifted, 0, count) })
        }
    }

    override fun finish(): OfflineDictationPipeline.Observation.Partial? = finish {}

    override fun finish(late: (OfflineDictationPipeline.Observation.Partial) -> Unit): OfflineDictationPipeline.Observation.Partial? {
        val asr = active ?: return null
        val heard = balances.toList() // the next utterance clears [balances] before late words come
        val read = {
            asr.finish { tokens ->
                LiveWordDeltaReducer().update(tokens, heard.size) { from, to -> heard.subList(from, to).filterNotNull() }
                    ?.let { words -> late(partial(words)) }
            }
        }
        val shown = guarded { show(if (diagnostics == null) read() else diagnostics.tokens(0, finish = true, read)) }
        complete = !failed && asr.finishComplete
        return shown
    }

    private fun partial(words: List<LiveWord>) =
        OfflineDictationPipeline.Observation.Partial(words.joinToString(" ") { it.text }, words)

    private fun show(tokens: List<StreamingAsr.Token>): OfflineDictationPipeline.Observation.Partial? {
        val words = reducer.update(tokens, balances.size) { from, to -> balances.subList(from, to).filterNotNull() }
            ?: return null
        return partial(words)
    }

    private fun guarded(read: () -> OfflineDictationPipeline.Observation.Partial?) = try {
        read()
    } catch (_: RuntimeException) {
        failed = true
        release()
        null
    }

    override fun reset() {
        release()
        failed = false
        complete = true
        balances.clear()
        reducer.reset()
    }

    private fun release() {
        try { active?.reset() } catch (_: RuntimeException) { failed = true }
        active = null
    }
}
