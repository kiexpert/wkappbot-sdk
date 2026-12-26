package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** A logical capture-channel lane (channel 0 = left, 1 = right), never a measured position or a speaker identity. */
internal enum class LiveWordLane { LEFT, CENTER, RIGHT }

/** One word of the live row. [stable] words are no longer expected to change; the tail may be rewritten. */
internal data class LiveWord(val text: String, val stable: Boolean, val lane: LiveWordLane = LiveWordLane.CENTER,
    val startSeconds: Float = 0f)

/** A recognizer language: each one has its own recognizer instance and thread, never one auto-language decode. */
internal enum class LiveLanguage { KOREAN, ENGLISH }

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
    /** One 20 ms frame. [balanceDb] is channel 0 over channel 1 in dB, null for mono. Null = nothing changed. */
    fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial?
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
        var same = 0
        while (same < texts.size - 1 && same < previous.size && texts[same] == previous[same]) same++
        previous = texts
        val next = words.mapIndexed { i, (start, text) ->
            val from = frameOf(start).coerceIn(0, framesHeard)
            val to = (words.getOrNull(i + 1)?.let { frameOf(it.first) } ?: framesHeard).coerceIn(from, framesHeard)
            LiveWord(text, i < same, StereoLaneClassifier.lane(balanceAt(from, maxOf(to, minOf(from + 1, framesHeard)))), start)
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

/** One daemon thread per language for the whole process: a recognizer is only ever touched from its own language's thread. */
internal object LiveWordLaneThreads {
    private val threads = ConcurrentHashMap<LiveLanguage, Executor>()
    fun of(language: LiveLanguage): Executor = threads.computeIfAbsent(language) {
        Executors.newSingleThreadExecutor { work ->
            Thread(work, "appbot-live-words-${language.name.lowercase()}").apply { isDaemon = true }
        }
    }
}

/**
 * One language's recognizer for one utterance. [offer] copies the frame into a bounded queue and returns at once. A new
 * utterance is a new instance, so a late result of an earlier one has nowhere to appear.
 */
private class LanguageLane(private val asr: StreamingAsr, private val thread: Executor, private val maxQueuedFrames: Int) {
    private class Heard(val frames: Int, val tokens: List<StreamingAsr.Token>)
    private val queue = ArrayDeque<ShortArray>() // guards itself, [draining] and [closed]
    private var draining = false
    private var closed = false
    private var decoded = 0 // lane thread only
    @Volatile private var heard: Heard? = null
    /** Failed, or hopelessly behind: this lane is gone for the utterance. */
    @Volatile var dropped = false
        private set
    private val reducer = LiveWordDeltaReducer()
    private var seen = 0
    var words = emptyList<LiveWord>()
        private set

    init { thread.execute(::resetEngine) }

    fun offer(pcm: ShortArray, offset: Int, count: Int) {
        val wake = synchronized(queue) {
            if (closed) return
            if (queue.size >= maxQueuedFrames) null else {
                queue.addLast(pcm.copyOfRange(offset, offset + count))
                !draining.also { draining = true }
            }
        }
        if (wake == null) drop() else if (wake) thread.execute(::drain)
    }

    /** Takes what the lane thread has decoded since the last call. */
    fun poll(balanceAt: (Int, Int) -> List<Float>) {
        val latest = heard ?: return
        if (latest.frames == seen) return
        seen = latest.frames
        words = reducer.update(latest.tokens, latest.frames, balanceAt) ?: words
    }

    fun close() {
        synchronized(queue) {
            if (closed) return
            closed = true
            queue.forEach { it.fill(0) }
            queue.clear()
        }
        thread.execute(::resetEngine)
    }

    private fun drop() { dropped = true; close() }

    private fun drain() {
        while (true) {
            val frame = synchronized(queue) {
                queue.removeFirstOrNull() ?: run { draining = false; return }
            }
            try {
                heard = Heard(++decoded, asr.feed(frame, 0, frame.size))
            } catch (_: RuntimeException) {
                drop()
            } finally {
                frame.fill(0)
            }
        }
    }

    private fun resetEngine() {
        try { asr.reset() } catch (_: RuntimeException) { dropped = true }
    }
}

/**
 * [LiveWordStream] over one [StreamingAsr] per language, each of which may still be loading (or absent): [engine] is asked
 * at each utterance start. Korean is the primary lane: without it there is no stream, and when it is lost the caller's own
 * preview takes over. Words of all lanes are merged by start time. No call here waits for a recognizer.
 */
internal class StreamingLiveWords(
    private val maxQueuedFrames: Int = MAX_QUEUED_FRAMES,
    private val thread: (LiveLanguage) -> Executor = LiveWordLaneThreads::of,
    private val engine: (LiveLanguage) -> StreamingAsr?,
) : LiveWordStream {
    private var lanes = emptyList<LanguageLane>()
    private var shown = emptyList<LiveWord>()
    private val balances = ArrayList<Float?>()
    override val failed: Boolean get() = lanes.firstOrNull()?.dropped == true

    override fun begin(): Boolean {
        reset()
        val primary = engine(LiveLanguage.KOREAN) ?: return false
        // One instance never serves two lanes.
        lanes = (listOf(LiveLanguage.KOREAN to primary) + LiveLanguage.entries.filter { it != LiveLanguage.KOREAN }
            .mapNotNull { language -> engine(language)?.let { language to it } })
            .distinctBy { it.second }
            .map { (language, asr) -> LanguageLane(asr, thread(language), maxQueuedFrames) }
        return true
    }

    override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
        if (lanes.isEmpty() || failed) return null
        balances.add(balanceDb)
        lanes.forEach { it.offer(pcm, offset, count) }
        lanes.forEach { lane -> lane.poll { from, to -> balances.subList(from, to).filterNotNull() } }
        if (failed) return null
        val words = lanes.filterNot { it.dropped }.flatMap { it.words }.sortedBy { it.startSeconds }
        if (words.isEmpty() || words == shown) return null
        shown = words
        return OfflineDictationPipeline.Observation.Partial(words.joinToString(" ") { it.text }, words)
    }

    override fun reset() {
        lanes.forEach { it.close() }
        lanes = emptyList()
        shown = emptyList()
        balances.clear()
    }

    private companion object {
        /** 10 s of 20 ms frames: more than a catch-up burst after a slow decode; a lane further behind is dropped. */
        const val MAX_QUEUED_FRAMES = 500
    }
}
