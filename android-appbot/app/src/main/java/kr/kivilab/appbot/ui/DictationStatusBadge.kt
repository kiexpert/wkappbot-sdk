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

    data class Diagnostics(val peakQueueMs: Long?, val lexicalCount: Long,
        val lexicalLastMs: Long, val lexicalMaxMs: Long)

    data class Model(val tracks: Int, val queuedMs: Long?, val droppedFrames: Long?, val droppedSamples: Long?,
        val silentStreams: Long, val rtf: Float?, val correctingMs: Long? = null, val threads: Threads? = null,
        val diagnostics: Diagnostics? = null, val history: List<DictationMetricHistory.Point> = emptyList(),
        val acoustic: WkHushCaptureTracker.Evidence? = null)

    /** [tracks] is the current presentation-row count, NOT a physical or WkHush tracker count.
     * A missing queue or measurement remains null; frames and samples are distinct units. */
    fun from(tracks: Int, queuedSamples: Int?, droppedFrames: Long?, droppedSamples: Long?, silentStreams: Long,
        wallUs: Long, audioMs: Long, correctingMs: Long? = null, threads: Threads? = null,
        diagnostics: Diagnostics? = null, history: List<DictationMetricHistory.Point> = emptyList(), acoustic: WkHushCaptureTracker.Evidence? = null): Model {
        val rtf = if (audioMs > 0) wallUs.coerceAtLeast(0L) / 1000f / audioMs else null
        return Model(tracks.coerceAtLeast(0), queuedSamples?.coerceAtLeast(0)?.toLong()?.times(1000L)?.div(16_000),
            droppedFrames?.coerceAtLeast(0L), droppedSamples?.coerceAtLeast(0L), silentStreams.coerceAtLeast(0L),
            rtf, correctingMs?.coerceAtLeast(0L), threads, diagnostics, history, acoustic)
    }

    /** Null without a model, so a closed capture draws no badge at all. */
    fun line(model: Model?): String? = model?.let { m ->
        val rtf = m.rtf?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "—"
        buildString {
            append("화면 행 ").append(m.tracks).append(" · 큐 ").append(m.queuedMs?.let { "${it}ms" } ?: "—")
                .append(" · 어절검토 RTF ").append(rtf)
            m.correctingMs?.let { append(" · 교정 ").append(String.format(Locale.ROOT, "%.1fs", it / 1000f)) }
        }
    }

    fun presentation(model: Model?): Triple<String?, String?, List<DictationMetricHistory.Point>> =
        Triple(line(model), details(model), model?.history ?: emptyList())

    /** Counts only. RTF is cumulative lexical-probe compute/audio, not overall latency. */
    fun details(model: Model?): String? = model?.let { m ->
        buildString {
            append("음향 트래커(WK-Hush): ")
            val evidence = m.acoustic
            val a = evidence?.counts
            if (evidence == null || a == null) append("미연결")
            else append("활성 ").append(a.active).append('/').append(evidence.capturePeak)
                .append(" · 후보 ").append(a.spawned).append(" · 음향합의 ").append(a.accepted)
                .append("\n음향 만료 ").append(a.expired).append(" · 용량탈락 ").append(a.capEvictions)
            evidence?.let { append("\n음향 입력 ").append(it.fedFrames).append(" · 누락 ").append(it.droppedFrames)
                .append(" · 재설정 ").append(it.routeResets) }
            append(" · 무음 스트림 ").append(m.silentStreams)
            append("\n드롭 프레임 ").append(m.droppedFrames ?: "—")
                .append(" · 드롭 샘플 ").append(m.droppedSamples ?: "—")
            m.diagnostics?.let { d ->
                append("\n최대 큐 ").append(d.peakQueueMs?.let { "${it}ms" } ?: "—")
                    .append(" · 어절검토 ").append(d.lexicalCount).append("회")
                if (d.lexicalCount > 0) append("\n최근/최대 어절검토 계산 ")
                    .append(d.lexicalLastMs).append('/').append(d.lexicalMaxMs).append("ms")
            }
            m.threads?.let { append("\n스레드 ").append(it.active).append('/').append(it.peak) }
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
