package kr.kivilab.appbot.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale

/** Only expanded metrics draw a graph; the main stenography strip remains compact. */
@Composable
internal fun DictationMetricGraph(samples: List<DictationMetricHistory.Point>) {
    if (samples.size < 2) return // no made-up history
    val duration = samples.last().monotonicMs - samples.first().monotonicMs
    if (duration <= 0) return
    val colors = MaterialTheme.colorScheme
    val queueMax = samples.mapNotNull { it.queuedMs }.maxOrNull()
    val rtfMax = samples.mapNotNull { it.lexicalRtf }.maxOrNull()
    val activeMax = samples.mapNotNull { it.acousticActive }.maxOrNull()
    if (queueMax == null && rtfMax == null && activeMax == null) return
    Text("실측 ${duration / 1000}s · 큐(ms) / 누적 어절검토 RTF",
        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    if (activeMax != null) {
        Text("음향 후보 활성 최고 $activeMax · 누적 후보 ${samples.last().acousticSpawned ?: "—"}",
            style = MaterialTheme.typography.labelSmall, color = colors.secondary)
        Canvas(Modifier.fillMaxWidth().height(27.dp).testTag("dictation_acoustic_graph")
            .semantics { contentDescription = "실측 음향 후보 활성 그래프, 최고 $activeMax" }) {
            var previous: Offset? = null
            var previousMs = samples.first().monotonicMs
            val scale = activeMax.coerceAtLeast(1).toFloat()
            for (p in samples) {
                val current = p.acousticActive?.let { value ->
                    Offset(2f + (size.width - 4f).coerceAtLeast(0f) * ((p.monotonicMs - samples.first().monotonicMs).toFloat() / duration.toFloat()),
                        2f + (size.height - 4f).coerceAtLeast(0f) * (1f - value / scale))
                }
                if (current != null) {
                    drawCircle(colors.secondary, radius = 1.5f, center = current)
                    previous?.takeIf { p.monotonicMs - previousMs <= 1_000L }?.let {
                        drawLine(colors.secondary, it, current, strokeWidth = 2f)
                    }
                }
                previous = current
                previousMs = p.monotonicMs
            }
        }
    }
    if (queueMax != null) {
        Text("큐 최고 ${queueMax}ms", style = MaterialTheme.typography.labelSmall, color = colors.primary)
        Canvas(Modifier.fillMaxWidth().height(27.dp).testTag("dictation_queue_graph")
            .semantics { contentDescription = "실측 큐 시간 그래프, 최고 ${queueMax}밀리초" }) {
            var previous: Offset? = null
            var previousMs = samples.first().monotonicMs
            val scale = queueMax.coerceAtLeast(1L).toFloat()
            for (p in samples) {
                val current = p.queuedMs?.let { value ->
                    Offset(2f + (size.width - 4f).coerceAtLeast(0f) * ((p.monotonicMs - samples.first().monotonicMs).toFloat() / duration.toFloat()),
                        2f + (size.height - 4f).coerceAtLeast(0f) * (1f - value / scale))
                }
                if (current != null) {
                    drawCircle(colors.primary, radius = 1.5f, center = current)
                    previous?.takeIf { p.monotonicMs - previousMs <= 1_000L }?.let {
                        drawLine(colors.primary, it, current, strokeWidth = 2f)
                    }
                }
                previous = current
                previousMs = p.monotonicMs
            }
        }
    }
    if (rtfMax != null) {
        val formatted = String.format(Locale.ROOT, "%.2f", rtfMax)
        Text("RTF 최고 $formatted", style = MaterialTheme.typography.labelSmall, color = colors.tertiary)
        Canvas(Modifier.fillMaxWidth().height(27.dp).testTag("dictation_rtf_graph")
            .semantics { contentDescription = "실측 누적 어절검토 RTF 그래프, 최고 $formatted" }) {
            var previous: Offset? = null
            var previousMs = samples.first().monotonicMs
            val scale = rtfMax.coerceAtLeast(0.01f)
            for (p in samples) {
                val current = p.lexicalRtf?.let { value ->
                    Offset(2f + (size.width - 4f).coerceAtLeast(0f) * ((p.monotonicMs - samples.first().monotonicMs).toFloat() / duration.toFloat()),
                        2f + (size.height - 4f).coerceAtLeast(0f) * (1f - value / scale))
                }
                if (current != null) {
                    drawCircle(colors.tertiary, radius = 1.5f, center = current)
                    previous?.takeIf { p.monotonicMs - previousMs <= 1_000L }?.let {
                        drawLine(colors.tertiary, it, current, strokeWidth = 2f)
                    }
                }
                previous = current
                previousMs = p.monotonicMs
            }
        }
    }
}
