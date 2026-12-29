package kr.kivilab.appbot.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * Default-OFF opt-in switch for the declarative `ui.render/v1` surface.
 * SharedPreferences `appbot_ui_slot` / `enabled` (default `false`, mirroring the `appbot_wkadb` switch).
 * When ON, the host reads only `$HOME/ui/<screen>.json` (HOME = `filesDir/work/home`, see `ExecTool.home`)
 * and renders it iff [UiSlotHost] validates it; missing, oversized or invalid files return `null`
 * and the caller keeps drawing the existing screen unchanged.
 */
internal object UiSlotFeature {
    const val PREFS = "appbot_ui_slot"
    const val KEY_ENABLED = "enabled"
    const val SCREEN_HOME = "wkhush_home"

    fun isEnabled(context: Context): Boolean = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
    } catch (_: Exception) {
        false
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** `$HOME/ui/<screen>.json` — the only guest file the host ever reads for this screen. */
    fun homeFile(context: Context, screen: String = SCREEN_HOME): File =
        File(File(context.filesDir, "work/home"), "ui/$screen.json")

    /** Validated document when the flag is ON, the file is readable and `doc.screen` matches; otherwise null. */
    fun load(context: Context, screen: String = SCREEN_HOME): UiSlotHost.Doc? = try {
        if (!isEnabled(context)) null
        else UiSlotHost.loadFromFile(homeFile(context, screen))?.takeIf { it.screen == screen }
    } catch (_: Exception) {
        null
    }
}

/**
 * Reads the opt-in document once per composition. Flag OFF / no file / invalid file -> `null`
 * (never throws), so the existing 속삭속기 UI stays byte-for-byte the same path.
 */
@Composable
internal fun rememberUiSlotHomeDoc(screen: String = UiSlotFeature.SCREEN_HOME): UiSlotHost.Doc? {
    val context = LocalContext.current.applicationContext
    return remember(screen) { UiSlotFeature.load(context, screen) }
}

/** 5 semantic tone tokens -> MaterialTheme color slots. No guest color string ever reaches Compose. */
@Composable
private fun toneColor(tone: String): Color = when (tone) {
    "info" -> MaterialTheme.colorScheme.primary
    "ok" -> MaterialTheme.colorScheme.tertiary
    "warn" -> MaterialTheme.colorScheme.secondary
    "danger" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/**
 * Thin fixed renderer for a validated `ui.render/v1` document: only the 4 fixed slot types
 * (`hint`, `badge_row`, `card`, `action_button`) drawn as Compose `Text` / `Card` / `Button`.
 * Arbitrary HTML, WebView, URLs, images and scripts: none. Only [UiSlotHost.Doc] values produced
 * by [UiSlotHost.validateJson] / [UiSlotHost.applyPatch] are accepted by type.
 */
@Composable
internal fun UiSlotSurface(
    doc: UiSlotHost.Doc,
    modifier: Modifier = Modifier,
    onAction: (String) -> Unit = {},
) {
    Column(
        modifier = modifier.testTag("ui_slot_surface"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        doc.title?.let { title ->
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().testTag("ui_slot_title"),
            )
        }
        for (slot in doc.slots) {
            key(slot.id) {
                when (slot) {
                    is UiSlotHost.Slot.Hint -> UiSlotHint(slot)
                    is UiSlotHost.Slot.BadgeRow -> UiSlotBadgeRow(slot)
                    is UiSlotHost.Slot.Card -> UiSlotCard(slot)
                    is UiSlotHost.Slot.ActionButton -> UiSlotActionButton(slot, onAction)
                }
            }
        }
    }
}

@Composable
private fun UiSlotHint(slot: UiSlotHost.Slot.Hint) {
    Text(
        slot.text,
        modifier = Modifier.fillMaxWidth().testTag(slot.id),
        style = MaterialTheme.typography.bodyMedium,
        color = toneColor(slot.tone),
        softWrap = true,
    )
}

/** One `Text` with per-badge tone spans and `softWrap = true` — the wrapped `" · "` join equals `DictationStatusBadge.line()`. */
@Composable
private fun UiSlotBadgeRow(slot: UiSlotHost.Slot.BadgeRow) {
    val text = buildAnnotatedString {
        slot.badges.forEachIndexed { i, badge ->
            if (i > 0) append(" · ")
            withStyle(SpanStyle(color = toneColor(badge.tone))) { append(badge.text) }
        }
    }
    Text(
        text,
        modifier = Modifier.fillMaxWidth().testTag(slot.id),
        style = MaterialTheme.typography.labelSmall,
        softWrap = true,
    )
}

@Composable
private fun UiSlotCard(slot: UiSlotHost.Slot.Card) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag(slot.id),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            slot.title?.let {
                Text(it, style = MaterialTheme.typography.titleSmall, color = toneColor(slot.tone))
            }
            slot.body?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = slot.maxLines ?: 4)
            }
            slot.footer?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun UiSlotActionButton(slot: UiSlotHost.Slot.ActionButton, onAction: (String) -> Unit) {
    Button(
        onClick = { onAction(slot.action) },
        enabled = slot.enabled,
        modifier = Modifier.fillMaxWidth().testTag(slot.id),
    ) {
        Text(slot.label)
    }
}
