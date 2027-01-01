package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Fixed-width style for every updating dictation text (`FontFamily.Monospace` +
 * `fontFeatureSettings = "tnum"`): updating token codes, counters, timers or digits keep
 * the same character width, so the whole line stops wobbling.
 */
@Composable
internal fun dictationMonoStyle(base: TextStyle): TextStyle = base.copy(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = DictationShorthandPresentation.TABULAR_FIGURES_FEATURE,
    letterSpacing = 0.sp,
)

/** The title and status occupy the same vertical slot as the accessible capture control. */
@Composable
internal fun DictationCompactGuideHeader(title: String, line: DictationGuidePresentation.Line,
                                        control: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().testTag("dictation_guide_header"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            // Wrap instead of clipping required information at unusually large font scale
            // or narrow window widths. Normal Guide fits a single compact status line.
            Text(line.text, modifier = Modifier.testTag("dictation_guide_current_state")
                .semantics { stateDescription = line.detail },
                color = if (line.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onPrimaryContainer,
                style = dictationMonoStyle(MaterialTheme.typography.labelMedium))
        }
        control()
    }
}

/** Use the same fixed-width memo typography in production and same-width density QA.
 * Intrinsic glyph size is respected; no forced row height or clipped font. */
@Composable
internal fun dictationMemoStyle(compact: Boolean): TextStyle = dictationMonoStyle(
    MaterialTheme.typography.bodyMedium.copy(
        fontSize = (if (compact) 13 else 14).sp, lineHeight = (if (compact) 15 else 16).sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both),
    )
)
