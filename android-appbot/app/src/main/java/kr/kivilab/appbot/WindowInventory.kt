package kr.kivilab.appbot

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** Read-only, OS-exposed window capabilities. No text, input actions, capture, or new permissions. */
internal object WindowInventory {
    private const val MAX_WINDOWS = 48
    private const val MAX_DEPTH = 24
    private const val MAX_NODES = 600
    private const val MAX_EDGES = 2400
    internal data class Window(val display: Int, val info: AccessibilityWindowInfo, val
        root: AccessibilityNodeInfo?, val pkg: String?, val bounds: Rect)
    private data class Walk(val maxNodes: Int, val maxDepth: Int, var nodes: Int = 0,
        var edges: Int = 0, var truncated: Boolean = false, var filtered: Boolean = false)

    private fun error(code: String) = JSONObject().put("error", code)
    private fun error(code: String, message: String) = JSONObject().put("error", code).put("message", message)
    private fun rect(r: Rect) = JSONArray(listOf(r.left, r.top, r.right, r.bottom))
    private fun sensitive(node: AccessibilityNodeInfo): Boolean = node.isPassword ||
        (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)

    internal fun displays(svc: AppBotA11yService): List<Pair<Int, List<AccessibilityWindowInfo>>> {
        if (Build.VERSION.SDK_INT < 30) return listOf(0 to svc.windows)
        val exposed = svc.windowsOnAllDisplays
        return (0 until exposed.size()).map { exposed.keyAt(it) to exposed.valueAt(it) }
    }

    internal data class Scan(val window: Window?, val reason: String?) {
        val readable: Boolean get() = reason == null
    }

    private fun inspect(display: Int, w: AccessibilityWindowInfo, ownPackage: String): Scan {
        val ime = w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        val bounds = Rect().also { w.getBoundsInScreen(it) }
        if (w.id < 0 || bounds.isEmpty) return Scan(null, "invalid_window")
        val raw = w.root
        val root = raw?.takeIf { it.windowId == w.id }
        val pkg = root?.packageName?.toString()?.takeIf { it.isNotBlank() }
        val facts = raw?.let {
            val sameWindow = root != null
            WindowRootFacts(it.windowId, pkg, sameWindow && it.isVisibleToUser, sameWindow && sensitive(it))
        }
        val reason = windowRootReason(w.id, ime, facts, ownPackage)
        val exposed = ime || (pkg != null && applicationPackageAllowed(pkg))
        return Scan(if (exposed) Window(display, w, root, pkg, bounds) else null, reason)
    }

    private fun resolve(display: Int, w: AccessibilityWindowInfo, ownPackage: String): Scan? =
        if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION || w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            inspect(display, w, ownPackage) else null

    internal fun kakaoWindows(svc: AppBotA11yService): List<KakaoWindow<AccessibilityNodeInfo>> =
        displays(svc).flatMap { (display, windows) ->
            windows.mapNotNull { info ->
                if (info.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
                val scan = inspect(display, info, svc.packageName)
                val w = scan.window?.takeIf { scan.readable && it.pkg == KakaoTools.PKG }
                    ?: return@mapNotNull null
                w.root?.let { KakaoWindow(KakaoWindowKey(display, info.id), it) }
            }
        }

    private fun meta(w: Window, readable: Boolean) = JSONObject()
        .put("packageName", w.pkg ?: JSONObject.NULL).put("displayId", w.display)
        .put("windowId", w.info.id)
        .put("type", if (w.info.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) "ime" else "application")
        .put("active", w.info.isActive).put("focused", w.info.isFocused)
        .put("accessibilityFocused", w.info.isAccessibilityFocused)
        .put("layer", w.info.layer).put("bounds", rect(w.bounds))
        .put("treeAvailable", readable)

    fun read(): JSONObject {
        val svc = AppBotA11yService.instance ?: return error("accessibility_unavailable")
        val visible = displays(svc)
        val result = JSONArray()
        val summary = JSONArray()
        var truncated = false
        for ((display, windows) in visible) {
            val applications = windows.count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val reasons = linkedMapOf<String, Int>()
            var inspected = 0
            for (info in windows) {
                if (inspected >= MAX_WINDOWS || result.length() >= MAX_WINDOWS) { truncated = true; break }
                val scan = resolve(display, info, svc.packageName) ?: continue
                inspected++
                if (info.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val key = scan.reason ?: "readable"
                    reasons[key] = (reasons[key] ?: 0) + 1
                }
                scan.window?.let { result.put(meta(it, scan.readable)) }
            }
            summary.put(JSONObject().put("displayId", display).put("osApplicationWindows", applications)
                .put("applicationOutcomes", JSONObject(reasons)))
        }
        return JSONObject().put("windows", result).put("displayIds", JSONArray(visible.map { it.first }))
            .put("displaySummary", summary)
            .put("allDisplaysSupported", Build.VERSION.SDK_INT >= 30).put("limit", MAX_WINDOWS)
            .put("truncated", truncated)
    }

    private fun walk(node: AccessibilityNodeInfo, w: Window, depth: Int, state: Walk): JSONObject? {
        if (node.windowId != w.info.id || node.packageName?.toString() != w.pkg ||
            !node.isVisibleToUser || sensitive(node)) {
            state.filtered = true
            return null
        }
        val b = Rect().also { node.getBoundsInScreen(it) }
        if (!b.intersect(w.bounds)) { state.filtered = true; return null }
        if (state.nodes >= state.maxNodes) { state.truncated = true; return null }
        val i = state.nodes++
        val child = JSONArray()
        val role = when {
            node.isEditable -> "editor"
            node.isCheckable -> "checkable"
            node.isClickable -> "control"
            node.isScrollable -> "scrollable"
            else -> "view"
        }
        if (depth >= state.maxDepth) {
            if (node.childCount > 0) state.truncated = true
        } else for (j in 0 until node.childCount) {
            if (state.nodes >= state.maxNodes || state.edges >= MAX_EDGES) {
                state.truncated = true
                break
            }
            state.edges++
            val next = node.getChild(j)
            if (next == null) { state.filtered = true; continue }
            walk(next, w, depth + 1, state)?.let { child.put(it) }
        }
        return JSONObject().put("index", i).put("role", role).put("bounds", rect(b))
            .put("editable", node.isEditable).put("focused", node.isFocused)
            .put("accessibilityFocused", node.isAccessibilityFocused)
            .put("clickable", node.isClickable).put("enabled", node.isEnabled)
            .put("scrollable", node.isScrollable)
            .put("supportsSetText", node.isEditable && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
            .put("children", child)
    }

    fun tree(a: JSONObject): JSONObject {
        if ((a.keys().asSequence().toSet() - setOf("packageName", "displayId", "windowId", "maxDepth", "maxNodes")).isNotEmpty())
            return error("invalid_arguments")
        val pkg = (a.opt("packageName") as? String)?.takeIf { it.isNotBlank() && it.length <= 250 }
        val display = (a.opt("displayId") as? Int)?.takeIf { it >= 0 }
        val window = (a.opt("windowId") as? Int)?.takeIf { it >= 0 }
        val missing = listOfNotNull("packageName".takeIf { pkg == null }, "displayId".takeIf { display == null },
            "windowId".takeIf { window == null })
        if (missing.isNotEmpty())
            return error("invalid_target", "missing or invalid required fields: ${missing.joinToString(", ")} (take all three from a11y_windows)")
        if (pkg == null || display == null || window == null) return error("invalid_target")
        val maxDepth = (if (a.has("maxDepth")) a.opt("maxDepth") as? Int else 12)
            ?.takeIf { it in 0..MAX_DEPTH } ?: return error("invalid_limits")
        val maxNodes = (if (a.has("maxNodes")) a.opt("maxNodes") as? Int else 200)
            ?.takeIf { it in 1..MAX_NODES } ?: return error("invalid_limits")
        val svc = AppBotA11yService.instance ?: return error("accessibility_unavailable")
        fun exact(): Scan? {
            val info = displays(svc).firstOrNull { it.first == display }?.second
                ?.firstOrNull { it.id == window } ?: return null
            return resolve(display, info, svc.packageName)?.takeIf { it.window?.pkg == pkg }
        }
        val scan = exact() ?: return error("window_not_available")
        val w = scan.window ?: return error("window_not_available")
        if (!scan.readable) return error("tree_unavailable")
        val root = w.root ?: return error("tree_unavailable")
        val state = Walk(maxNodes, maxDepth)
        val output = walk(root, w, 0, state) ?: return error("tree_unavailable")
        // Re-resolve after fetching descendants; never return an older snapshot for a vanished,
        // replaced, resized, or re-typed target. Legacy active-window routes are not consulted.
        val current = exact()?.takeIf { it.readable }?.window
            ?.takeIf { it.info.type == w.info.type && it.root == root && it.bounds == w.bounds } ?: return error("window_changed")
        return meta(current, true).put("tree", output).put("nodeCount", state.nodes)
            .put("truncated", state.truncated).put("filtered", state.filtered)
            .put("maxNodes", maxNodes).put("maxDepth", maxDepth).put("structureOnly", true)
    }
}
