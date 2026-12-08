package kr.kivilab.appbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Fires shortly after the post-update relaunch alarm; posts the tap-to-open notification only if MainActivity never came up. */
class RelaunchCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppReplacedReceiver.notifyIfNotRelaunched(context, intent.getLongExtra("since", 0L))
    }
}
