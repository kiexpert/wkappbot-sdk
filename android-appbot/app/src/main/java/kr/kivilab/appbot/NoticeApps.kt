package kr.kivilab.appbot

import android.content.Context
import android.content.Intent

/** The apps whose notifications become device events, picked by the owner on the phone. Nothing is picked at first. */
internal object NoticeApps {
    fun prefs(ctx: Context) = ctx.getSharedPreferences("appbot_notices", Context.MODE_PRIVATE)
    fun picked(ctx: Context): Set<String> = prefs(ctx).getStringSet("apps", null)?.toSet().orEmpty()
    fun set(ctx: Context, apps: Set<String>) { prefs(ctx).edit().putStringSet("apps", apps).apply() }

    /** Apps with a launcher icon, as (label, package). */
    fun launchable(ctx: Context): List<Pair<String, String>> {
        val pm = ctx.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .filter { it.second != ctx.packageName }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }
}
