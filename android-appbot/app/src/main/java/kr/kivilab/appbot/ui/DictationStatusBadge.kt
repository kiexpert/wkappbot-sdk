package kr.kivilab.appbot.ui

import java.util.Locale

/** One-line, presentation-only status badge built from numbers the live snapshot already holds:
 * live rows, capture queue, drops, silent streams, lexical-probe RTF and the correcting wait.
 * Nothing here reads text, audio, a model or a file. A field with no measured source stays
 * null and is left out of the line instead of being invented (see [Threads]). */
internal object DictationStatusBadge {
    /** Extra exposure proposal only: no capture publishes a thread count yet, so [Model.threads]
     * stays null in production and the line omits it until a producer supplies real numbers. */
    data class Threads(val active: Int, val peak: Int)

    data class Model(val tracks: Int, val queuedMs: Long, val dropped: Long, val silentStreams: Long,
        val rtf: Float?, val correctingMs: Long? = null, val threads: Threads? = null)

    /** [queuedSamples] and [wallUs] are the existing capture-queue and worker-timing units.
     * [correctingMs] is the observed wait of the ended row for its final text; null when none waits. */
    fun from(tracks: Int, queuedSamples: Int, droppedFrames: Long, droppedSamples: Long, silentStreams: Long,
        wallUs: Long, audioMs: Long, correctingMs: Long? = null, threads: Threads? = null): Model {
        val rtf = if (audioMs > 0) wallUs.coerceAtLeast(0L) / 1000f / audioMs else null
        return Model(tracks.coerceAtLeast(0), queuedSamples.coerceAtLeast(0).toLong() * 1000L / 16_000,
            droppedFrames.coerceAtLeast(0L) + droppedSamples.coerceAtLeast(0L), silentStreams.coerceAtLeast(0L),
            rtf, correctingMs?.coerceAtLeast(0L), threads)
    }

    /** Null without a model, so a closed capture draws no badge at all. */
    fun line(model: Model?): String? = model?.let { m ->
        val rtf = m.rtf?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"
        buildString {
            append("트랙 ").append(m.tracks).append(" · 큐 ").append(m.queuedMs).append("ms · 드롭 ")
                .append(m.dropped).append(" · 무음 ").append(m.silentStreams).append(" · RTF ").append(rtf)
            m.correctingMs?.let { append(" · 교정 ").append(String.format(Locale.ROOT, "%.1fs", it / 1000f)) }
            m.threads?.let { append(" · 스레드 ").append(it.active).append('/').append(it.peak) }
        }
    }

    /** Elapsed wait of the sentence rows that ended and still await their final text ("correcting").
     * Presentation timing only: each waiting sentence is timed from when it was first observed, and a
     * sentence keeps its own time when an older waiting row leaves before it. Clears when none waits. */
    class CorrectingWait(private val now: () -> Long = System::currentTimeMillis) {
        private val since = HashMap<Long, Long>()
        @Synchronized fun observe(correctingUtterances: List<Long>): Long? {
            if (correctingUtterances.isEmpty()) { since.clear(); return null }
            val at = now()
            val waiting = correctingUtterances.toSet()
            since.keys.retainAll(waiting)
            var longest: Long? = null
            for (utterance in correctingUtterances) {
                val elapsed = (at - since.getOrPut(utterance) { at }).coerceAtLeast(0L)
                if (longest == null || elapsed > longest) longest = elapsed
            }
            return longest
        }
        @Synchronized fun observe(correctingUtterance: Long?): Long? =
            observe(if (correctingUtterance == null) emptyList() else listOf(correctingUtterance))
    }
}
