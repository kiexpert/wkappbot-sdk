package kr.kivilab.appbot.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Subtle, decorative TIME strip (oldest to newest, right-aligned). Not a room map:
 * bar height is the observed amplitude bin only, never position, confidence or a source count.
 * No layout size, gestures, focus or accessibility nodes. Foreground transcript remains primary. */
internal fun Modifier.dictationAcousticBackdrop(
    evidence: DictationAcousticEvidence.View?, color: Color,
): Modifier = if (evidence == null) this else drawBehind {
    if (size.width <= 0f || size.height <= 0f) return@drawBehind
    // Mono uncertainty indicator: a horizontal, fixed UI haze, never a source
    // marker. No estimated angle/range exists; no mapping to a physical point.
    if (evidence.levels.any { it > 0 }) {
        val h = minOf(size.height, 28.dp.toPx())
        drawOval(
            color = color.copy(alpha = color.alpha * .025f),
            topLeft = Offset(0f, size.height - h),
            size = Size(size.width, h),
        )
    }
    val slot = size.width / DictationAcousticEvidence.MAX_CELLS
    val gap = minOf(slot * .25f, 4.dp.toPx())
    val height = minOf(size.height, 38.dp.toPx())
    val first = DictationAcousticEvidence.MAX_CELLS - evidence.levels.size
    evidence.levels.forEachIndexed { index, level ->
        if (level > 0) {
            val strength = level.coerceIn(0, 4) / 4f
            val h = height * strength
            val width = slot - gap
            drawRoundRect(
                color = color.copy(alpha = color.alpha * (.025f + .055f * strength)),
                topLeft = Offset((first + index) * slot + gap / 2f, size.height - h),
                size = Size(width, h),
                cornerRadius = CornerRadius(minOf(2.dp.toPx(), width / 2f, h / 2f)),
            )
        }
    }
}
