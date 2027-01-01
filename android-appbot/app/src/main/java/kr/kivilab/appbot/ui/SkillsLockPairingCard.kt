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
import kr.kivilab.appbot.R
import kr.kivilab.appbot.SkillsLockPairingSetting
import kr.kivilab.appbot.WkadbPolicy

/**
 * skills_lock_pairing — owner switch for the opt-in 24-hour pairing skills-lock receipt, under 고급 설정 > 개발툴.
 *
 * Only this app screen can turn it on (SwitchActor.OWNER): the `app_settings_set` tool may read it and turn it off,
 * but never on, so an AI under the skills-lock cannot loosen its own lock. Turning it off forgets every pairing
 * receipt at once.
 */
@Composable
fun SkillsLockPairingCard() {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(SkillsLockPairingSetting.isEnabled(ctx)) }
    Card(modifier = Modifier.fillMaxWidth().testTag("settings_skills_lock_pairing_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.settings_skills_lock_pairing_title),
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = { on ->
                        SkillsLockPairingSetting.setEnabled(ctx, on, WkadbPolicy.SwitchActor.OWNER)
                        enabled = SkillsLockPairingSetting.isEnabled(ctx)
                    },
                    modifier = Modifier.testTag("settings_skills_lock_pairing_switch"),
                )
            }
            Text(
                stringResource(R.string.settings_skills_lock_pairing_summary),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
