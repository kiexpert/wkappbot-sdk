package kr.kivilab.appbot

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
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
        Triple("app_launch", "Launch an app by exact package name or unique visible label; verify its foreground window", JSONObject()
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
            label.isNotBlank() -> {
                val apps = launchableApps(ctx)
                val exact = apps.filter { it.first.equals(label, ignoreCase = true) }.distinctBy { it.second }
                // Zero matches and several matches are different answers: name the candidates either way, so the
                // caller can retry with an exact package instead of guessing (a label that only contains the
                // text, e.g. Claude in Claude Duet, is offered as a candidate, never launched on its own).
                exact.singleOrNull()?.second ?: return candidates(
                    if (exact.isEmpty()) "app_label_not_found" else "app_label_not_unique",
                    exact.ifEmpty { apps.filter { it.first.contains(label, ignoreCase = true) }.distinctBy { it.second } })
            }
            else -> return refused("invalid_target", "give packageName or label")
        }
        if (!pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) || pkg.length > 250)
            return refused("invalid_target", "supply an exact Android package name")
        val svc = AppBotA11yService.instance
            ?: return refused("accessibility_unavailable", "cannot verify the foreground window")
        val own = pkg == ctx.packageName
        if (own) focusedWindow(svc, pkg)?.let { return verified(pkg, it, "already_foreground") }
        val existing = if (own) {
            try {
                val tasks = ctx.getSystemService(ActivityManager::class.java).appTasks.orEmpty()
                val known = tasks.mapNotNull { task -> task.taskInfo?.baseIntent?.component?.let { it to task } }
                val ownerAuth = known.firstOrNull { (component, _) ->
                    component.packageName == pkg && component.className == OwnerGitEnrollmentActivity::class.java.name
                }?.second
                val main = known.firstOrNull { (component, _) ->
                    component.packageName == pkg && component.className == MainActivity::class.java.name
                }?.second
                (if (GitHubOwnerPrompt.request.value != null) ownerAuth ?: main else main)
                    ?: known.firstOrNull { it.first.packageName == pkg }?.second
                    ?: if (tasks.isEmpty()) null else return refused("existing_task_unconfirmed",
                        "AppBot already has tasks; refusing to relaunch over an unconfirmed screen")
            } catch (_: Exception) {
                return refused("existing_task_unconfirmed", "Could not inspect AppBot's existing tasks; no launcher request was sent")
            }
        } else null
        val action = if (existing != null) {
            try {
                // Android foregrounds our own task without sending a launcher Intent to singleTask MainActivity.
                existing.moveToFront()
            } catch (_: Exception) {
                return refused("resume_rejected", "Android did not restore the existing AppBot task; it was not relaunched")
            }
            "resumed_existing"
        } else {
            val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
                ?: return refused("not_launchable", "Android has no visible launcher activity for the package")
            try {
                svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                return refused("launch_rejected", "Android rejected the launcher request")
            }
            "launched"
        }
        val window = awaitVerifiedForeground(poll = { focusedWindow(svc, pkg) }, pause = { Thread.sleep(250) })
            ?: return refused("foreground_unconfirmed", "$action requested; no focused target window was observed", requested = true)
        return verified(pkg, window, action)
    }

    private fun verified(pkg: String, window: ForegroundWindow, action: String): String =
        JSONObject().put("ok", true).put("package", pkg).put("foregroundVerified", true)
            .put("action", action).put("displayId", window.displayId).put("windowId", window.windowId).toString()

    private fun focusedWindow(svc: AppBotA11yService, pkg: String): ForegroundWindow? {
        // The globally active root must belong to the target, not just a background window
        // with per-display focus. Require Android's exact focused window to match that root.
        if (AppBotA11yService.instance !== svc) return null
        val root = svc.rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg && it.isVisibleToUser }
            ?: return null
        val matches = WindowInventory.displays(svc).flatMap { (display, windows) ->
            windows.filter {
                it.id == root.windowId && it.id >= 0 && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    it.isFocused && it.root == root
            }.map { ForegroundWindow(display, it.id) }
        }
        return matches.singleOrNull()
    }

    private fun refused(code: String, detail: String, requested: Boolean = false): String =
        JSONObject().put("ok", false).put("error", code).put("detail", detail)
            .put("launchRequested", requested).put("foregroundVerified", false).toString()

    private fun candidates(code: String, apps: List<Pair<String, String>>): String = JSONObject(refused(code,
        if (apps.isEmpty()) "no launchable app has that label; call app_list" else "retry with one packageName from candidates"))
        .put("candidates", JSONArray(apps.sortedBy { it.first.lowercase() }.take(20).map {
            JSONObject().put("label", it.first).put("package", it.second) })).toString()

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
