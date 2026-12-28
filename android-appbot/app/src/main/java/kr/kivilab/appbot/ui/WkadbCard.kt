package kr.kivilab.appbot.ui

import android.content.Context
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
import kr.kivilab.appbot.WkadbOwnerSwitch
import kr.kivilab.appbot.WkadbPolicy.SwitchActor
import kr.kivilab.appbot.WkadbSwitchStore

/** The Android SharedPreferences side of the wkadb owner switch (`appbot_wkadb`, default OFF). */
private class WkadbPrefsStore(ctx: Context) : WkadbSwitchStore {
    private val prefs = ctx.getSharedPreferences("appbot_wkadb", Context.MODE_PRIVATE)
    override val enabled: Boolean get() = prefs.getBoolean("enabled", false)
    override val generation: Long get() = prefs.getLong("generation", 0L)
    override fun write(enabled: Boolean, generation: Long) {
        prefs.edit().putBoolean("enabled", enabled).putLong("generation", generation).apply()
    }
}

/**
 * wkadb — the virtual-display channel card under 고급 설정 > 개발툴.
 *
 * Minimal skeleton: the Shizuku UserService binding, the display lifecycle and the MCP tools (`wkadb_*`) come in the
 * next step. Until then the switch cannot turn on, so it is greyed out and the card says only that this is being
 * prepared: it asks the owner to install nothing.
 */
@Composable
fun WkadbCard() {
    val ctx = LocalContext.current.applicationContext
    val store = remember { WkadbPrefsStore(ctx) }
    val grant = remember { WkadbOwnerSwitch(store) }
    var enabled by remember { mutableStateOf(grant.enabled) }
    Card(modifier = Modifier.fillMaxWidth().testTag("settings_wkadb_card")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_wkadb_title), modifier = Modifier.weight(1f))
                // only turning off works until the Shizuku binding exists
                Switch(checked = enabled, enabled = enabled, onCheckedChange = { on ->
                    if (!on) {
                        grant.disable(SwitchActor.OWNER)
                        enabled = grant.enabled
                    }
                }, modifier = Modifier.testTag("settings_wkadb_switch"))
            }
            Text(stringResource(R.string.settings_wkadb_summary), style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.settings_wkadb_status_shizuku),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("settings_wkadb_status"),
            )
        }
    }
}
