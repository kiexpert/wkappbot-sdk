package kr.kivilab.appbot.ui

/** Producer-thread owned, never a word/phoneme classifier, VAD or archive. Only
 * numerical acoustic evidence escapes this object. One native runner per route. */
internal class WkHushCaptureTracker private constructor(private var handle: Long, private val codes: WkHushRank15Capture?) : AutoCloseable {
    data class Counts(val active: Int, val peak: Int, val spawned: Long, val accepted: Long, val expired: Long, val capEvictions: Long)
    data class Evidence(val counts: Counts?, val capturePeak: Int, val fedFrames: Long,
        val droppedFrames: Long, val routeResets: Long)
    /** Only producer mutates; UI receives immutable snapshots, never PCM. */
    class Metrics {
        private var peak = 0
        private var fed = 0L
        private var drops = 0L
        private var resets = 0L
        fun resetRoute() { resets++ }
        fun frame(counts: Counts?): Evidence {
            if (counts == null) drops++ else { fed++; peak = maxOf(peak, counts.peak) }
            return Evidence(counts, peak, fed, drops, resets)
        }
    }
    private val raw = LongArray(6)
    private val candidates = LongArray(10)
    private var lastSpawned = 0L
    fun feed(pcm: ShortArray, count: Int, current: () -> Boolean = { true }): Counts? {
        if (handle == 0L || count !in 1..minOf(pcm.size, 320)) return null
        return try {
            if (!Native.feed(handle, pcm, count, raw)) { close(); null }
            else {
                val spawned = raw[2]
                codes?.let { adapter ->
                    // Optional extraction never changes native numeric tracking.
                    try {
                        val n = if (spawned != lastSpawned) Native.candidates(handle, candidates) else 0
                        adapter.feed(pcm, count, candidates, n, current)
                    } catch (_: LinkageError) { adapter.disable() }
                    catch (_: RuntimeException) { adapter.disable() }
                }
                lastSpawned = spawned
                Counts(raw[0].toInt(), raw[1].toInt(), spawned, raw[3], raw[4], raw[5])
            }
        } catch (_: LinkageError) { close(); null }
        catch (_: RuntimeException) { close(); null }
    }
    fun candidateMetrics() = codes?.snapshot()
    /** Newest up to two native candidate records ([id, born_ms, last_support_ms, evidence, cross_support]), or -1. */
    fun newestCandidates(out: LongArray): Int {
        val owned = handle
        if (owned == 0L || out.size < 10) return -1
        return try { Native.candidates(owned, out) }
        catch (_: LinkageError) { -1 }
        catch (_: RuntimeException) { -1 }
    }
    fun reset() {
        codes?.reset(); lastSpawned = 0
        if (handle != 0L) try { if (!Native.reset(handle)) close() }
        catch (_: LinkageError) { close() }
        catch (_: RuntimeException) { close() }
    }
    override fun close() {
        codes?.close()
        val owned = handle
        handle = 0L
        if (owned != 0L) try { Native.destroy(owned) } catch (_: LinkageError) {}
    }
    object Native {
        @JvmStatic external fun create(): Long
        @JvmStatic external fun feed(handle: Long, pcm: ShortArray, count: Int, out: LongArray): Boolean
        @JvmStatic external fun candidates(handle: Long, out: LongArray): Int
        @JvmStatic external fun reset(handle: Long): Boolean
        @JvmStatic external fun destroy(handle: Long)
    }
    companion object {
        fun open(output: WkHushRank15Capture.Output? = null): WkHushCaptureTracker? = try {
            System.loadLibrary("wk_shorthand_jni")
            Native.create().takeIf { it != 0L }?.let { WkHushCaptureTracker(it, output?.let(::WkHushRank15Capture)) }
        } catch (_: LinkageError) { null }
        catch (_: RuntimeException) { null }
    }
}
