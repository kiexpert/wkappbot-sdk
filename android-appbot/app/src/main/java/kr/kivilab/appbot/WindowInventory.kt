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
    private data class Window(val display: Int, val info: AccessibilityWindowInfo, val
        root: AccessibilityNodeInfo?, val pkg: String?, val bounds: Rect)
    private data class Walk(val maxNodes: Int, val maxDepth: Int, var nodes: Int = 0,
        var edges: Int = 0, var truncated: Boolean = false, var filtered: Boolean = false)

    private fun error(code: String) = JSONObject().put("error", code)
    private fun rect(r: Rect) = JSONArray(listOf(r.left, r.top, r.right, r.bottom))
    private fun allowedApp(pkg: String) = pkg != "android" && !pkg.startsWith("com.android.") &&
        !pkg.endsWith(".packageinstaller") && !pkg.endsWith(".permissioncontroller")
    private fun sensitive(node: AccessibilityNodeInfo): Boolean = node.isPassword ||
        (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)

    private fun displays(svc: AppBotA11yService): List<Pair<Int, List<AccessibilityWindowInfo>>> {
        if (Build.VERSION.SDK_INT < 30) return listOf(0 to svc.windows)
        val exposed = svc.windowsOnAllDisplays
        return (0 until exposed.size()).map { exposed.keyAt(it) to exposed.valueAt(it) }
    }

    private fun resolve(display: Int, w: AccessibilityWindowInfo): Window? {
        val ime = w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        if (w.id < 0 || (!ime && w.type != AccessibilityWindowInfo.TYPE_APPLICATION)) return null
        val bounds = Rect().also { w.getBoundsInScreen(it) }
        if (bounds.isEmpty) return null
        val root = w.root?.takeIf { it.windowId == w.id }
        val pkg = root?.packageName?.toString()?.takeIf { it.isNotBlank() }
        if (!ime && (pkg == null || !allowedApp(pkg))) return null
        // IMEs are sometimes present as windows without an exposed root. Do not guess the package.
        return Window(display, w, root, pkg, bounds)
    }

    private fun canTree(w: Window, svc: AppBotA11yService): Boolean {
        val root = w.root ?: return false
        // Own app Settings can contain credentials; if our own keyboard is visible its same
        // package name is fine because IME output remains structure-only and separately scoped.
        return w.pkg != null && root.isVisibleToUser && !sensitive(root) &&
            (w.info.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD || w.pkg != svc.packageName)
    }

    private fun meta(w: Window, svc: AppBotA11yService) = JSONObject()
        .put("packageName", w.pkg ?: JSONObject.NULL).put("displayId", w.display)
        .put("windowId", w.info.id)
        .put("type", if (w.info.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) "ime" else "application")
        .put("active", w.info.isActive).put("focused", w.info.isFocused)
        .put("accessibilityFocused", w.info.isAccessibilityFocused)
        .put("layer", w.info.layer).put("bounds", rect(w.bounds))
        .put("treeAvailable", canTree(w, svc))

    fun read(): JSONObject {
        val svc = AppBotA11yService.instance ?: return error("accessibility_unavailable")
        val visible = displays(svc)
        val result = JSONArray()
        var truncated = false
        outer@ for ((display, windows) in visible) for (info in windows) {
            val w = resolve(display, info) ?: continue
            if (result.length() >= MAX_WINDOWS) { truncated = true; break@outer }
            result.put(meta(w, svc))
        }
        return JSONObject().put("windows", result).put("displayIds", JSONArray(visible.map { it.first }))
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
            ?: return error("invalid_target")
        val display = (a.opt("displayId") as? Int)?.takeIf { it >= 0 } ?: return error("invalid_target")
        val window = (a.opt("windowId") as? Int)?.takeIf { it >= 0 } ?: return error("invalid_target")
        val maxDepth = (if (a.has("maxDepth")) a.opt("maxDepth") as? Int else 12)
            ?.takeIf { it in 0..MAX_DEPTH } ?: return error("invalid_limits")
        val maxNodes = (if (a.has("maxNodes")) a.opt("maxNodes") as? Int else 200)
            ?.takeIf { it in 1..MAX_NODES } ?: return error("invalid_limits")
        val svc = AppBotA11yService.instance ?: return error("accessibility_unavailable")
        fun exact(): Window? = displays(svc).firstOrNull { it.first == display }?.second
            ?.firstOrNull { it.id == window }?.let { resolve(display, it) }?.takeIf { it.pkg == pkg }
        val w = exact() ?: return error("window_not_available")
        if (!canTree(w, svc)) return error("tree_unavailable")
        val root = w.root ?: return error("tree_unavailable")
        val state = Walk(maxNodes, maxDepth)
        val output = walk(root, w, 0, state) ?: return error("tree_unavailable")
        // Re-resolve after fetching descendants; never return an older snapshot for a vanished,
        // replaced, resized, or re-typed target. Legacy active-window routes are not consulted.
        val current = exact()?.takeIf { it.info.type == w.info.type && it.root == root &&
            it.bounds == w.bounds && canTree(it, svc) } ?: return error("window_changed")
        return meta(current, svc).put("tree", output).put("nodeCount", state.nodes)
            .put("truncated", state.truncated).put("filtered", state.filtered)
            .put("maxNodes", maxNodes).put("maxDepth", maxDepth).put("structureOnly", true)
    }
}
