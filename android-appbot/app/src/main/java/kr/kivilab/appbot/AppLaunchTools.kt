package kr.kivilab.appbot

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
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
    private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("app_list", "List launchable apps (label, package)", JSONObject()),
        Triple("app_launch", "Launch an external app by exact package name or unique visible label; AppBot itself stays in the background", JSONObject()
            .put("packageName", str("Exact package name, e.g. com.android.settings"))
            .put("label", str("Visible app label to match when packageName is not given"))),
        Triple("app_focus", "Bring AppBot's own screen to the front (owner-approved, explicit: REORDER_TO_FRONT of MainActivity) and verify it is the top resumed activity. Optional displayId asks for a display (0 = phone screen; a DeX/external monitor has another id) through ActivityOptions.setLaunchDisplayId, and the answer names requestedDisplayId, actualDisplayId, displayMatches and the active display ids. Return the owner to the previous app with global_action back", JSONObject()
            .put("displayId", int("Display to bring AppBot onto (0 = the phone screen; others = DeX/external). Omit to bring the task forward on the display it already sits on"))),
        Triple("intent", "Fire a generic intent (deep link): an action, optional data URI, optional string extras. ACTION_VIEW of an http(s) URL opens inside AppBot's own browser (the owner taps Done to return); extras.external=\"true\" or any non-web intent uses the outside app", JSONObject()
            .put("action", str("e.g. android.intent.action.VIEW, android.intent.action.DIAL"))
            .put("data", str("A URI, e.g. https://..., tel:..., geo:..."))
            .put("extras", JSONObject().put("type", "object").put("description", "Flat string key/value extras"))),
    )

    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()
    val DESTRUCTIVE: Set<String> = setOf("app_launch", "app_focus", "intent")

    /** While the owner's GitHub sign-in screen is up, nothing is brought over it: the answer says where it stands. */
    internal fun signInAnswer(name: String, inProgress: Boolean, phase: String): String? =
        if (!inProgress || name !in DESTRUCTIVE) null else JSONObject().put("ok", false)
            .put("error", "owner_github_sign_in_in_progress").put("phase", phase)
            .put("message", "The owner is signing in to GitHub on the phone. Repeat this call after that screen is closed.")
            .toString()

    fun call(ctx: Context, name: String, a: JSONObject): String? =
        signInAnswer(name, GitHubOwnerPrompt.inProgress(), GitHubOwnerPrompt.status()) ?: perform(ctx, name, a)

    private fun perform(ctx: Context, name: String, a: JSONObject): String? = when (name) {
        "app_list" -> list(ctx)
        "app_launch" -> launch(ctx, a.optString("packageName"), a.optString("label"))
        "app_focus" -> focusSelf(ctx, a)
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
        // The request is already running inside AppBot's Android service. Do not touch
        // its tasks or focus, even when a caller uses app_launch for its own package.
        if (pkg == ctx.packageName) return JSONObject().put("ok", true).put("package", pkg)
            .put("action", "background_service").put("foregroundVerified", false)
            .put("launchRequested", false).toString()
        val svc = AppBotA11yService.instance
            ?: return refused("accessibility_unavailable", "cannot verify the foreground window")
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: return refused("not_launchable", "Android has no visible launcher activity for the package")
        try {
            // Only the normal OS launcher intent. No coordinate guess, URL, or access bypass.
            svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            return refused("launch_rejected", "Android rejected the launcher request")
        }
        val window = awaitVerifiedForeground(poll = { focusedWindow(svc, pkg) }, pause = { Thread.sleep(250) })
            ?: return refused("foreground_unconfirmed", "launcher request was sent; no focused target window was observed", requested = true)
        return JSONObject().put("ok", true).put("package", pkg).put("foregroundVerified", true)
            .put("displayId", window.displayId).put("windowId", window.windowId).toString()
    }

    /**
     * Owner 2026-12-19: a screen test needs AppBot in front and the owner cannot do that himself while he types in another app. This is the one
     * explicit road: the accessibility service (allowed to start activities from the background) starts MainActivity with REORDER_TO_FRONT.
     * Owner 2026-12-31: a phone with a DeX monitor has several displays and the old check only proved MainActivity.topResumed while hard-coding
     * display 0, so an existing task on the DeX display read as success. The check now reads the window's real display. With displayId the launch
     * goes through the public ActivityOptions.setLaunchDisplayId (an existing task is moved there when Android allows it) and only that display
     * counts as verified. Core candidate: yes, Windows analogue: SetForegroundWindow on the AppBot window.
     */
    private fun focusSelf(ctx: Context, a: JSONObject): String {
        val active = activeDisplays(ctx)
        if (AppFocusReport.badDisplayArgument(a)) return AppFocusReport.rejected("invalid_target",
            "displayId must be a whole non-negative display id (0 = the phone screen)", null, active).toString()
        val requested = AppFocusReport.requestedDisplay(a)
        val svc = AppBotA11yService.instance ?: return AppFocusReport.rejected("accessibility_unavailable",
            "cannot start an activity from the background without the accessibility service", requested, active).toString()
        if (requested != null && !AppFocusReport.displayKnown(requested, active))
            return AppFocusReport.unknownDisplay(requested, active).toString()
        try {
            val intent = Intent(ctx, MainActivity::class.java)
            if (requested == null) {
                svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } else {
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(requested)
                svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), options.toBundle())
            }
        } catch (_: Exception) {
            return AppFocusReport.rejected("focus_rejected", "Android rejected the request to bring AppBot forward", requested, active).toString()
        }
        // Two equal sightings in a row settle it. With a requested display only that display counts, and the
        // poll keeps waiting for it so Android can move an existing task there before a mismatch is reported.
        val attempts = if (requested == null) 10 else 20
        val seen = ArrayList<Int?>()
        var confirmed: Int? = null
        for (i in 0 until attempts) {
            seen.add(if (MainActivity.topResumed) MainActivity.topResumedDisplay.takeIf { it >= 0 } else null)
            confirmed = AppFocusReport.confirmed(requested, seen)
            if (confirmed != null) break
            if (i + 1 < attempts) Thread.sleep(150)
        }
        val actual = confirmed ?: AppFocusReport.finalDisplay(requested, seen)
        return AppFocusReport.report(ctx.packageName, requested, actual, activeDisplays(ctx)).toString()
    }

    /** Every attached display Android reports right now: 0 is the phone screen, a DeX monitor has its own id. */
    private fun activeDisplays(ctx: Context): List<Int> {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return emptyList()
        return runCatching {
            dm.displays?.filter { it.state != android.view.Display.STATE_OFF }?.map { it.displayId }
        }.getOrNull() ?: emptyList()
    }

    /** Read fresh on every call: the windows, the active one, and whether an expected package is the focused window. */
    private fun intentScreen(svc: AppBotA11yService, expected: Set<String>): IntentScreen {
        val apps = svc.allWindows().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val front = svc.rootInActiveWindow?.let { root ->
            val title = apps.firstOrNull { it.id == root.windowId }?.title ?: ""
            "${root.windowId}:${root.packageName ?: ""}:$title"
        }
        return IntentScreen(apps.map { "${it.id}:${it.root?.packageName ?: ""}:${it.title ?: ""}" }.toSet(),
            front, expected.firstNotNullOfOrNull { focusedWindow(svc, it) })
    }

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
        // A web page the owner should see opens INSIDE AppBot (BrowserActivity, Done returns), not in an outside app.
        InAppIntentRoute.inAppUrl(action, data, extras)?.let { return openInApp(ctx, it) }
        return try {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (data.isNotBlank()) intent.data = Uri.parse(data)
            extras?.keys()?.forEach { k -> intent.putExtra(k, extras.optString(k)) }
            // The accessibility service may start activities from the background; the application context may not.
            val svc = AppBotA11yService.instance
            // Which app this goes to, asked before the start; MATCH_DEFAULT_ONLY is the rule startActivity applies.
            val expected = IntentOutcome.expectedPackages(
                ctx.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName)
            val before = svc?.let { intentScreen(it, expected) }
            (svc ?: ctx).startActivity(intent)
            IntentOutcome.of(action, expected, before, { svc?.let { intentScreen(it, expected) } }, { Thread.sleep(200) }).toString()
        } catch (e: Exception) {
            // ActivityNotFoundException / SecurityException (missing permission) / bad URI, all alike:
            // the OS's own permission and resolution model is the real boundary here, not this catch.
            JSONObject().put("ok", false).put("error", "intent failed: ${e.message}").toString()
        }
    }

    /** Load [url] in the in-app browser and bring it to the foreground; the owner taps Done in BrowserActivity to come back. */
    private fun openInApp(ctx: Context, url: String): String = try {
        val page = BrowserController.open(ctx, url)
        BrowserController.needHuman(ctx, "페이지 확인 (완료를 누르면 돌아가요)")
        JSONObject().put("ok", true).put("route", "in_app_browser").put("url", url)
            .put("title", page.optString("title")).put("status", page.optInt("status")).toString()
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("error", "in-app open failed: ${e.message ?: e.javaClass.simpleName}")
            .put("route", "in_app_browser").toString()
    }
}

/**
 * Which `intent` calls open in AppBot's own browser: ACTION_VIEW of an http(s) page. Everything else (tel:, geo:, DIAL, a non-web
 * VIEW, ...) keeps the outside-app road, and `extras.external = "true"` forces the outside road for a web URL too.
 */
internal object InAppIntentRoute {
    private const val VIEW = "android.intent.action.VIEW"
    fun inAppUrl(action: String, data: String, extras: JSONObject?): String? {
        if (action != VIEW) return null
        if (extras?.optString("external")?.equals("true", ignoreCase = true) == true) return null
        if (data.length !in 1..4096 || data.any { it.isWhitespace() || it.isISOControl() }) return null
        val u = runCatching { java.net.URI(data) }.getOrNull() ?: return null
        if (u.scheme?.lowercase() !in setOf("http", "https") || u.host.isNullOrEmpty() || u.rawUserInfo != null) return null
        return data
    }
}
