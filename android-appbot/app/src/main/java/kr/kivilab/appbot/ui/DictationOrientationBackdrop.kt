package kr.kivilab.appbot.ui

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Centered passive reference plane in the transcript's background. This is session-relative
 * phone orientation only: no source marks, room geometry, aiming aid, or input gestures. */
internal fun Modifier.dictationOrientationBackdrop(
    orientation: State<DictationOrientationSample?>, enabled: Boolean, color: Color,
): Modifier = if (!enabled) this else drawBehind {
    val sample = orientation.value ?: return@drawBehind
    // A known gravity-referenced sensor supplies the horizontal frame; missing
    // provenance can show only the session-relative neutral reference.
    val level = sample.level
    val reference = (if (level != null)
        DictationOrientationReference.project(level.x, level.y, level.z, level.w)
    else DictationOrientationReference.project(sample.x, sample.y, sample.z, sample.w)) ?: return@drawBehind
    val scale = minOf(140.dp.toPx(), size.width * .48f, size.height * .43f)
    if (scale <= 0f) return@drawBehind
    val center = Offset(size.width / 2f, size.height / 2f)
    fun point(index: Int) = center + Offset(reference[index * 2] * scale, reference[index * 2 + 1] * scale)
    for (index in 0 until DictationOrientationReference.edgeCount()) {
        drawLine(
            color.copy(alpha = color.alpha * .075f),
            point(DictationOrientationReference.edgeStart(index)),
            point(DictationOrientationReference.edgeEnd(index)),
            strokeWidth = 1.dp.toPx(),
        )
    }
}
