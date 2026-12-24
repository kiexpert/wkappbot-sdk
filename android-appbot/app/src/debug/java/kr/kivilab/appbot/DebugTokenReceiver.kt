package kr.kivilab.appbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug builds only (this source set is not part of a release build): the emulator scripts get a client token here,
 * since the app keeps only digests. The manifest requires android.permission.DUMP, which `adb shell` holds and no app does.
 *
 * `--es name N` picks the client (default: the first); `--es runtimes on|off` sets the python3 / node switch.
 */
class DebugTokenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra("runtimes")?.let { RuntimeHost.setEnabled(context, it == "on") }
        val entries = ClientSessions.ensureAtLeastOne(context)
        val name = intent.getStringExtra("name")
        val entry = if (name == null) entries.firstOrNull() else entries.firstOrNull { it.name == name }
        val token = entry?.let { ClientSessions.freshSecret(it.id) ?: ClientSessions.rotate(context, it.id)?.secret }
        setResult(-1, token.orEmpty(), null)
    }
}
