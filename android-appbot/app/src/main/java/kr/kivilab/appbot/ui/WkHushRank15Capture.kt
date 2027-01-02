package kr.kivilab.appbot.ui

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Provisional acoustic span extraction. Native hop evidence is neither a
 * Rank15 code nor a syllable boundary. No VAD, labels, text or persisted PCM. */
internal class WkHushRank15Capture(private val output: Output) : AutoCloseable {
    fun interface Output {
        /** Producer-side route lifecycle: these must be quick, not disk I/O. */
        fun beginRoute(routeGeneration: Long, authorized: () -> Boolean) {}
        fun endRoute(routeGeneration: Long) {}
        /** Synchronous short callback: receiver must copy exact codes before
         * returning, enqueue only, and independently check route authorization. */
        fun offer(routeGeneration: Long, spanOrdinal: Long, codes: IntArray, spanSamples: Int, gainDb: Double)
    }
    data class Metrics(val retainedSpans: Long, val droppedSpans: Long, val originalCodes: Long,
        val gainCodes: Long, val noCodes: Long)
    private data class Pending(val ordinal: Long, val start: Long, var end: Long)
    private data class Work(val generation: Long, val pending: Pending, val pcm: ShortArray,
        val current: () -> Boolean)

    companion object {
        private const val PRE = 640  // 40 ms before hop decision
        // The old fixed POST=2240 (140 ms) cut every span at 15 sketch frames (frame 512
        // samples, hop 160), while most learned references are longer (median 19, p95 34, max
        // 128 frames) and cutting there lost top-1 9.4% -> 7.4%. A span now ends at the next
        // onset (the learned syllable end) and never later than the gallery ceiling.
        internal const val MAX_FRAMES = 128
        private const val SKETCH_FRAME = 512
        private const val SKETCH_HOP = 160
        /** Samples from `at - PRE` that give exactly MAX_FRAMES sketch codes: 512 + 127*160. */
        internal const val MAX_SPAN_SAMPLES = SKETCH_FRAME + (MAX_FRAMES - 1) * SKETCH_HOP
        /** Latest end after the onset when no next onset is known: MAX_SPAN_SAMPLES - PRE. */
        internal const val POST_MAX = MAX_SPAN_SAMPLES - PRE
        private const val HISTORY = 32768 // > MAX_SPAN_SAMPLES: one full span fits in the ring
        private const val CAP = 32
        private const val MAX_GAIN_DB = 24.0
        private val routeCounter = AtomicLong()
        /** Same production extractor on original or optionally a strictly
         * amplitude-only copy when original Rank15 yielded no code. */
        internal fun extract(pcm: ShortArray): Pair<IntArray, Double> {
            val raw = RetrySoundCode.sketch(pcm, pcm.size).toIntArray()
            if (raw.isNotEmpty()) return raw to 0.0
            val peak = pcm.maxOf { abs(it.toInt()) }
            if (peak == 0) return raw to 0.0
            // Do not clip, change pitch, synthesize data, or replace a valid raw code.
            val gain = min(10.0.pow(MAX_GAIN_DB / 20), 32767.0 / peak)
            if (gain <= 1.0) return raw to 0.0
            val scaled = ShortArray(pcm.size) { (pcm[it] * gain).roundToInt().coerceIn(-32768, 32767).toShort() }
            return try { RetrySoundCode.sketch(scaled, scaled.size).toIntArray() to (20 * log10(gain)).coerceAtMost(MAX_GAIN_DB) }
            finally { scaled.fill(0) }
        }
        /** One syllable span around a native candidate onset ([bornMs]) from a contiguous PCM buffer.
         * Same window and extractor as the capture producer, without a background worker.
         * [nextBornMs] is the following onset (<= bornMs or -1 when unknown): the span ends
         * there like the learned syllable span, and never later than [MAX_SPAN_SAMPLES]. */
        internal fun extractSpan(pcm: ShortArray, count: Int, bornMs: Long, nextBornMs: Long = -1L): IntArray {
            if (count < 512 || bornMs < 0 || bornMs > Long.MAX_VALUE / 16) return IntArray(0)
            val at = bornMs * 16
            val start = maxOf(0L, at - PRE).toInt().coerceAtMost(count)
            var end = minOf(count.toLong(), at + POST_MAX)
            if (nextBornMs > bornMs && nextBornMs <= Long.MAX_VALUE / 16) {
                end = minOf(end, nextBornMs * 16)
            }
            if (end - start < 512) return IntArray(0)
            val span = pcm.copyOfRange(start, end.toInt())
            return try { extract(span).first } finally { span.fill(0) }
        }
    }
    // Only the capture producer mutates PCM/history and pending spans.
    private val history = ShortArray(HISTORY)
    private val pending = ArrayDeque<Pending>(CAP)
    private var total = 0L
    private var lastId = -1L
    private val generation = AtomicLong(routeCounter.incrementAndGet())
    private var openedGeneration: Long? = null
    private val running = AtomicBoolean(true)
    private val queue = ArrayBlockingQueue<Work>(CAP)
    private val retained = AtomicLong()
    private val dropped = AtomicLong()
    private val originals = AtomicLong()
    private val gained = AtomicLong()
    private val empty = AtomicLong()
    fun snapshot() = Metrics(retained.get(), dropped.get(), originals.get(), gained.get(), empty.get())
    private val worker = Thread(::runWorker, "appbot-wkhush-rank15").apply { isDaemon = true; start() }
    fun feed(pcm: ShortArray, count: Int, records: LongArray, n: Int, current: () -> Boolean) {
        if (!running.get() || !current()) return
        if (n !in 0..2 || count !in 1..minOf(320, pcm.size)) { disable(); return }
        if (openedGeneration == null) {
            val epoch = generation.get()
            output.beginRoute(epoch) { running.get() && generation.get() == epoch && current() }
            openedGeneration = epoch
        }
        for (i in 0 until count) history[((total + i) % HISTORY).toInt()] = pcm[i]
        total += count
        // At most two new native candidates per two-hop producer read. IDs
        // are unique/increasing within each native reset; stale records repeat.
        for (i in 0 until n) {
            val id = records[5*i]
            val born = records[5*i+1]
            if (id <= lastId) continue
            lastId = id
            if (born < 0 || born > Long.MAX_VALUE / 16) { dropped.incrementAndGet(); continue }
            val at = born * 16
            if (at > total || at < total - 320) { dropped.incrementAndGet(); continue }
            if (pending.size == CAP) { dropped.incrementAndGet(); continue }
            // A later onset closes the previous span at that onset (the learned syllable end);
            // the newest span waits for its own next onset, capped at POST_MAX (128 frames).
            val prev = pending.lastOrNull()
            if (prev != null && at > prev.start && at < prev.end) prev.end = at
            pending.addLast(Pending(id, maxOf(0L, at-PRE), at + POST_MAX))
        }
        while (pending.isNotEmpty() && pending.first().end <= total) {
            val span = pending.removeFirst()
            if (span.start < total-HISTORY || !current() || queue.remainingCapacity() == 0) {
                dropped.incrementAndGet(); continue
            }
            val copy = ShortArray((span.end-span.start).toInt()) { history[((span.start+it)%HISTORY).toInt()] }
            if (queue.offer(Work(generation.get(), span, copy, current))) retained.incrementAndGet()
            else { copy.fill(0); dropped.incrementAndGet() }
        }
    }
    fun reset() {
        generation.set(routeCounter.incrementAndGet())
        val old = openedGeneration; openedGeneration = null
        if (old != null) try { output.endRoute(old) } catch (_: RuntimeException) {}
        history.fill(0); total = 0; lastId = -1
        dropped.addAndGet(pending.size.toLong()); pending.clear()
        // Purge queued revoked PCM without waiting for active extraction.
        // Active extraction checks epoch and always wipes its own borrowed copy.
        while (true) { val w = queue.poll() ?: break; w.pcm.fill(0); dropped.incrementAndGet() }
    }
    private fun valid(w: Work) = running.get() && generation.get() == w.generation && w.current()
    private fun runWorker() {
        try {
            while (running.get()) {
                val w = queue.take()
                try {
                    if (!valid(w)) { dropped.incrementAndGet(); continue }
                    val (codes, gain) = extract(w.pcm)
                    try {
                        if (!valid(w)) { dropped.incrementAndGet(); continue }
                        if (codes.isEmpty()) { empty.incrementAndGet(); continue }
                        output.offer(w.generation, w.pending.ordinal, codes, w.pcm.size, gain)
                        if (gain == 0.0) originals.incrementAndGet() else gained.incrementAndGet()
                    } finally { codes.fill(0) }
                } catch (_: RuntimeException) { dropped.incrementAndGet() }
                finally { w.pcm.fill(0) }
            }
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        finally {
            while (true) { val w = queue.poll() ?: break; w.pcm.fill(0); dropped.incrementAndGet() }
        }
    }
    fun disable() = close()
    override fun close() {
        if (running.getAndSet(false)) {
            reset(); worker.interrupt()
        }
    }
}
