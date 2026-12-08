package kr.kivilab.appbot

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * App-launch MCP tools (owner 2026-12-08 parity item 2): list/launch other apps and fire a generic
 * deep-link intent, same trust boundary as a11y_click already has -- nothing here reaches past
 * what Android itself allows this app's uid to start without a declared permission it lacks.
 */
object AppLaunchTools {
    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("app_list", "List launchable apps (label, package)", JSONObject()),
        Triple("app_launch", "Launch an app by exact package name, or by its visible label (case-insensitive, first match)", JSONObject()
            .put("packageName", str("Exact package name, e.g. com.android.settings"))
            .put("label", str("Visible app label to match when packageName is not given"))),
        Triple("intent", "Fire a generic intent (deep link): an action, optional data URI, optional string extras", JSONObject()
            .put("action", str("e.g. android.intent.action.VIEW, android.intent.action.DIAL"))
            .put("data", str("A URI, e.g. https://..., tel:..., geo:..."))
            .put("extras", JSONObject().put("type", "object").put("description", "Flat string key/value extras"))),
    )

    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()
    val DESTRUCTIVE: Set<String> = setOf("app_launch", "intent")

    fun call(ctx: Context, name: String, a: JSONObject): String? = when (name) {
        "app_list" -> list(ctx)
        "app_launch" -> launch(ctx, a.optString("packageName"), a.optString("label"))
        "intent" -> fireIntent(ctx, a.optString("action"), a.optString("data"), a.optJSONObject("extras"))
        else -> null
    }

    private fun launchableApps(ctx: Context): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
    }

    private fun list(ctx: Context): String {
        val out = JSONArray()
        for ((label, pkg) in launchableApps(ctx).sortedBy { it.first.lowercase() }) {
            out.put(JSONObject().put("label", label).put("package", pkg))
        }
        return JSONObject().put("ok", true).put("apps", out).toString()
    }

    private fun launch(ctx: Context, packageName: String, label: String): String {
        val pkg = when {
            packageName.isNotBlank() -> packageName
            label.isNotBlank() -> launchableApps(ctx).firstOrNull { it.first.equals(label, ignoreCase = true) }?.second
                ?: launchableApps(ctx).firstOrNull { it.first.contains(label, ignoreCase = true) }?.second
                ?: return JSONObject().put("ok", false).put("error", "no launchable app matches label: $label").toString()
            else -> return JSONObject().put("ok", false).put("error", "give packageName or label").toString()
        }
        Log.i("AppBotLaunch", "app_launch: $pkg")
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: return JSONObject().put("ok", false).put("error", "not launchable: $pkg").toString()
        return try {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            JSONObject().put("ok", true).put("package", pkg).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "launch failed: ${e.message}").toString()
        }
    }

    private fun fireIntent(ctx: Context, action: String, data: String, extras: JSONObject?): String {
        if (action.isBlank()) return JSONObject().put("ok", false).put("error", "give an action").toString()
        Log.i("AppBotLaunch", "intent: action=$action data=$data")
        return try {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (data.isNotBlank()) intent.data = Uri.parse(data)
            extras?.keys()?.forEach { k -> intent.putExtra(k, extras.optString(k)) }
            ctx.startActivity(intent)
            JSONObject().put("ok", true).put("action", action).toString()
        } catch (e: Exception) {
            // ActivityNotFoundException / SecurityException (missing permission) / bad URI, all alike:
            // the OS's own permission and resolution model is the real boundary here, not this catch.
            JSONObject().put("ok", false).put("error", "intent failed: ${e.message}").toString()
        }
    }
}
