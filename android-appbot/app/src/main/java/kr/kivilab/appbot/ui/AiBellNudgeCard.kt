package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.AiBellNudge
import kr.kivilab.appbot.R
import kr.kivilab.appbot.WkadbPolicy

/**
 * ai_bell_nudge — owner switch for the opt-in AI bell nudge, under 고급 설정 > 개발툴.
 *
 * Only this app screen can turn it on (SwitchActor.OWNER): the `app_settings_set` tool may read it and turn it off,
 * but never on — the nudge types a message into another app in the owner's name, so an AI cannot switch it on for itself.
 */
@Composable
fun AiBellNudgeCard() {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(AiBellNudge.isEnabled(ctx)) }
    Card(modifier = Modifier.fillMaxWidth().testTag("settings_ai_bell_nudge_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.settings_ai_bell_nudge_title),
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = { on ->
                        AiBellNudge.setEnabled(ctx, on, WkadbPolicy.SwitchActor.OWNER)
                        enabled = AiBellNudge.isEnabled(ctx)
                    },
                    modifier = Modifier.testTag("settings_ai_bell_nudge_switch"),
                )
            }
            Text(
                stringResource(R.string.settings_ai_bell_nudge_summary),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
