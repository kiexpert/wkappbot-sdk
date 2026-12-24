package kr.kivilab.appbot.ui

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Small passive reference graphic in the transcript's background. This is session-relative
 * phone orientation only: no source marks, room geometry, aiming aid, or input gestures. */
internal fun Modifier.dictationOrientationBackdrop(
    orientation: State<DictationOrientationSample?>, enabled: Boolean, color: Color,
): Modifier = if (!enabled) this else drawBehind {
    val sample = orientation.value ?: return@drawBehind
    val reference = DictationOrientationReference.project(sample.x, sample.y, sample.z, sample.w) ?: return@drawBehind
    val scale = minOf(44.dp.toPx(), size.width / 5f, size.height / 2f)
    if (scale <= 0f) return@drawBehind
    val center = Offset(scale + 4.dp.toPx(), size.height / 2f)
    fun point(index: Int) = center + Offset(reference[index * 2] * scale, reference[index * 2 + 1] * scale)
    for (index in 0 until DictationOrientationReference.edgeCount()) {
        drawLine(
            color.copy(alpha = color.alpha * .09f),
            point(DictationOrientationReference.edgeStart(index)),
            point(DictationOrientationReference.edgeEnd(index)),
            strokeWidth = 1.dp.toPx(),
        )
    }
}
