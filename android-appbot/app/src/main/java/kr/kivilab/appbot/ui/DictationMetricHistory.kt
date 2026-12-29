package kr.kivilab.appbot.ui

/**
 * Capture-worker-owned numeric samples, never transcript/audio. Snapshot is
 * immutable, bounded and memory-only; the UI never records its own samples.
 * Queue is current ms, RTF is the cumulative measured lexical-probe wall/audio
 * ratio (not an instantaneous decode or end-to-end latency).
 */
internal class DictationMetricHistory(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val capacity: Int = 120,
    private val periodMs: Long = 500L,
) {
    init {
        require(capacity in 1..120)
        require(periodMs >= 500)
    }
    data class Values(val queuedMs: Long?, val lexicalRtf: Float?, val acousticActive: Int? = null, val acousticSpawned: Long? = null)
    data class Point(val monotonicMs: Long, val queuedMs: Long?, val lexicalRtf: Float?, val acousticActive: Int? = null, val acousticSpawned: Long? = null)

    private val samples = ArrayDeque<Point>(capacity)
    private var last: Long? = null
    private var closed = false
    @Volatile private var published: List<Point> = emptyList()

    /** Only the real capture worker calls this; read() is skipped unless due. */
    @Synchronized fun sampleIfDue(authorized: () -> Boolean, read: () -> Values?) {
        if (closed || !authorized()) return
        val now = clockMs()
        val previous = last
        if (previous != null && (now < previous || now - previous < periodMs)) return
        val v = read() ?: return
        if (closed || !authorized()) return
        val queue = v.queuedMs?.takeIf { it >= 0 }
        val rtf = v.lexicalRtf?.takeIf { it.isFinite() && it >= 0f }
        val active = v.acousticActive?.takeIf { it >= 0 }
        val spawned = v.acousticSpawned?.takeIf { it >= 0 }
        if (queue == null && rtf == null && active == null) return
        if (samples.size == capacity) samples.removeFirst()
        samples.addLast(Point(now, queue, rtf, active, spawned))
        last = now
        published = samples.toList()
    }

    fun snapshot(): List<Point> = published

    @Synchronized fun close() {
        closed = true
        samples.clear()
        published = emptyList()
        last = null
    }
}
