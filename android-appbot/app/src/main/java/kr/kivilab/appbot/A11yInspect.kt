package kr.kivilab.appbot

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * a11y_inspect: one window rendered as an HTML page that looks like the screen (or as the same pruned JSON).
 * Tag schema shared with the Windows twin: geometry in the inline style (window-relative px), facts in data-*
 * attributes (data-name, data-aid, data-role, data-class, data-state, data-grap, data-help, data-keep-score,
 * data-win, data-display), the look from ONE shared style block and one class per role / state.
 * `keep` steers a score (match +1020, ancestors +300, siblings +100, other -20; a label next to a kept target
 * takes its score); [InspectPage] renders the tree and cuts it to `budget` (bytes).
 */
object A11yInspect {
    private fun s(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun i(d: String) = JSONObject().put("type", "integer").put("description", d)

    val PROPS: JSONObject = JSONObject()
        .put("format", s("html (default: a page that looks like the screen) or json"))
        .put("keep", s("Terms (separated by ; or ,) matched against name, id and description: those nodes and their labels are kept first under the budget"))
        .put("budget", i("Output size in bytes, 400..60000, default 6000, never exceeded; over it, wrapper panes go first and named or actionable nodes are kept best first"))
        .put("package", s("Package of the window (default: the topmost application window that is not AppBot's own)"))
        .put("windowId", i("Exact accessibility window id"))
        .put("displayId", i("Display to look on"))

    private const val MAX_NODES = 2500

    private class Counter(var n: Int = 0)

    private fun build(n: AccessibilityNodeInfo, ref: String, origin: Rect, c: Counter, parent: InspectPage.Node?, root: Boolean, pkg: String,
                      seen: HashSet<AccessibilityNodeInfo>): InspectPage.Node? {
        if (c.n >= MAX_NODES) return null
        c.n++
        val r = Rect(); n.getBoundsInScreen(r)
        val rel = Rect(r.left - origin.left, r.top - origin.top, r.right - origin.left, r.bottom - origin.top)
        val cls = n.className?.toString().orEmpty()
        val simple = cls.substringAfterLast('.')
        val text = ScreenSecret.nodeText(n.viewIdResourceName, n.text?.toString().orEmpty().trim())
        val desc = n.contentDescription?.toString().orEmpty().trim()
        val viewId = n.viewIdResourceName.orEmpty()
        var name = text.ifEmpty { desc }
        var src = "a11y"
        if (name.isEmpty() && viewId.isNotEmpty()) { name = viewId.substringAfter('/'); src = "res" }
        if (name.length > 80) name = name.take(80)
        val help = if (text.isNotEmpty() && desc.isNotEmpty() && desc != text) desc.take(80) else ""
        val state = ArrayList<String>()
        state.add(if (n.isEnabled) "enabled" else "disabled")
        if (n.isFocused) state.add("focused")
        if (n.isSelected) state.add("selected")
        if (n.isChecked) state.add("checked")
        if (n.isClickable) state.add("clickable")
        if (n.isScrollable) state.add("scrollable")
        if (n.isEditable) state.add("editable")
        if (!n.isVisibleToUser) state.add("offscreen")
        val (css, role, tag) = when {
            root -> Triple("win", "Window", "div")
            n.isEditable || simple.contains("EditText") -> Triple("input", "Edit", "div")
            simple.contains("CheckBox") || simple.contains("Switch") || simple.contains("Toggle") -> Triple("input", "CheckBox", "div")
            simple.contains("Radio") -> Triple("input", "RadioButton", "div")
            simple.contains("Button") -> Triple("btn", "Button", "button")
            simple.contains("Image") -> Triple("img", "Image", "div")
            simple.contains("RecyclerView") || simple.contains("ListView") || simple.contains("GridView") -> Triple("list", "List", "ul")
            simple.contains("Spinner") -> Triple("select", "ComboBox", "div")
            simple.contains("TabLayout") || simple.contains("Toolbar") || simple.contains("BottomNavigation") -> Triple("nav", "Tab", "nav")
            simple.contains("TextView") -> Triple("text", "Text", "span")
            n.isClickable -> Triple("btn", "Button", "button")
            else -> Triple("pane", "Pane", "div")
        }
        val node = InspectPage.Node(ref, css, tag, role, simple, name, src, viewId, help, state, intArrayOf(rel.left, rel.top, rel.width(), rel.height()), n.isClickable || n.isEditable || n.isCheckable)
        node.parent = parent
        var base = 0
        if (!n.isVisibleToUser) base -= 50
        if (rel.width() <= 0 || rel.height() <= 0) base -= 40
        if (!node.interactive && name.isEmpty()) base -= 10 else if (!node.interactive) base -= 5
        node.base = base
        // No depth cap: a deep wrapper chain is cut by MAX_NODES and by InspectPage.fit's byte budget instead.
        for (k in 0 until n.childCount) {
            val ch = n.getChild(k) ?: continue
            if (!seen.add(ch)) continue
            val cn = build(ch, "$ref.$k", origin, c, node, false, pkg, seen) ?: break
            cn.index = node.children.size
            node.children.add(cn)
        }
        return node
    }

    // ---- entry point -----------------------------------------------------------------------------------------------

    fun run(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkgArg = a.optString("package", "").takeIf { it.isNotBlank() }
        val win = if (a.has("windowId") && !a.isNull("windowId")) (a.opt("windowId") as? Number)?.toInt() else null
        val disp = if (a.has("displayId") && !a.isNull("displayId")) (a.opt("displayId") as? Number)?.toInt() else null
        val rootInfo = A11yLlmTools.resolveRoot(svc, pkgArg, win, disp)
            ?: return JSONObject().put("ok", false).put("error", "no_window").put("message", "No readable window for that package, windowId or displayId.")
        val json = a.optString("format", "html").lowercase() == "json"
        val budget = (if (a.has("budget")) (a.opt("budget") as? Number)?.toInt() else null)?.coerceIn(400, 60000) ?: 6000
        val terms = a.optString("keep", "").split(';', ',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val origin = Rect(); rootInfo.getBoundsInScreen(origin)
        val pkg = rootInfo.packageName?.toString().orEmpty()
        val counter = Counter()
        val root = build(rootInfo, "0", origin, counter, null, true, pkg, HashSet<AccessibilityNodeInfo>().also { it.add(rootInfo) })
            ?: return JSONObject().put("ok", false).put("error", "no_window").put("message", "The window has no readable tree.")
        val displayId = svc.displayOf(svc.allWindows().firstOrNull { it.id == rootInfo.windowId } ?: return JSONObject().put("ok", false).put("error", "no_window"))
        InspectPage.score(root, terms)
        val cx = InspectPage.Ctx(pkg, rootInfo.windowId, displayId, terms.isNotEmpty())

        val totalNodes = counter.n
        val fit = InspectPage.fit(root, cx, json, budget)
        val res = JSONObject().put("ok", true).put("format", if (json) "json" else "html").put("package", pkg)
            .put("windowId", cx.win).put("displayId", displayId).put("nodes", totalNodes).put("keptNodes", fit.keptNodes)
            .put("droppedNodes", fit.droppedNodes).put("fullBytes", fit.fullBytes).put("bytes", fit.bytes).put("budget", budget)
            .put("attrLevel", fit.level).put("truncated", fit.truncated)
        if (terms.isNotEmpty()) {
            res.put("keep", JSONArray(terms)).put("matchedNodes", InspectPage.count(root) { it.matched }).put("protectedNodes", InspectPage.count(root) { it.hasMatch })
        }
        if (totalNodes <= 1) res.put("reason", EmptyTreeReason.reason(EmptyTreeReason.NO_CHILD_NODES))
        res.put(if (json) "tree" else "html", if (json) JSONObject(fit.text) else fit.text)
        return res
    }
}
