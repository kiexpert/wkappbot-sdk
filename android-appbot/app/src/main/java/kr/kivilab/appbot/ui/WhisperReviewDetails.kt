package kr.kivilab.appbot.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.sp

/** Evidence only. Even a retry candidate is not inserted into the editable text. */
@Composable
internal fun WhisperReviewDetails(view: WhisperReviewStore.View) {
    val style = MaterialTheme.typography.bodySmall.copy(lineHeight = 16.sp)
    val lines = WhisperReviewPresentation.details(view)
    Text(lines, style = style, modifier = Modifier.testTag("whisper_review_details"))
}
