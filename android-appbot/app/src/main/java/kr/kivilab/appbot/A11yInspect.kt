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
 * takes its score); `budget` (bytes) then drops the lowest-scored subtrees first, one marker comment per dropped
 * subtree, then strips attributes: class/help/keep-score, then per-node win/display and state, then aid. Name,
 * geometry, role and grap are kept longest.
 */
object A11yInspect {
    private fun s(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun i(d: String) = JSONObject().put("type", "integer").put("description", d)

    val PROPS: JSONObject = JSONObject()
        .put("format", s("html (default: a page that looks like the screen) or json"))
        .put("keep", s("Terms (separated by ; or ,) matched against name, id and description: those nodes, their ancestors and neighbours survive the budget"))
        .put("budget", i("Output size in bytes, 400..60000, default 6000; lowest-scored nodes are dropped first, then minor attributes"))
        .put("package", s("Package of the window (default: the topmost application window that is not AppBot's own)"))
        .put("windowId", i("Exact accessibility window id"))
        .put("displayId", i("Display to look on"))

    private const val MAX_NODES = 2500
    private const val SHARED_CSS = "body{margin:0;background:#fff;font:11px sans-serif}[data-grap]{position:fixed;box-sizing:border-box;overflow:hidden}" +
        "[data-name]::after{content:attr(data-name);display:block;padding:1px 3px;color:#222;text-align:left;white-space:nowrap;overflow:hidden}" +
        "[data-name-src=res]::after{color:#999;font-size:9px}button{font:inherit;text-align:left;padding:0;margin:0}.win{background:#fafafa}.btn{background:#e3eaff;border:1px solid #6b86e0;border-radius:4px}" +
        ".input{background:#fff;border:1px solid #333}.img{background:#ddd}.list{border:1px dashed #999}.li{border-bottom:1px solid #ddd}" +
        ".nav{background:#eee}.select{border:1px solid #333}.disabled{opacity:.5}.focused{outline:2px solid #e60}.selected{background:#ffe9a8}"

    private class Node(
        val ref: String, val css: String, val tag: String, val role: String, val cls: String,
        val name: String, val nameSrc: String, val aid: String, val help: String,
        val state: List<String>, val rect: Rect, val interactive: Boolean,
    ) {
        val children = ArrayList<Node>()
        var parent: Node? = null
        var index = 0
        var depth = 0
        var base = 0
        var score = 0
        var sub = 0
        var matched = false
        var hasMatch = false
        var dropped = false
        var droppedCount = 0
    }

    // ---- model -----------------------------------------------------------------------------------------------------

    private class Counter(var n: Int = 0)

    private fun build(n: AccessibilityNodeInfo, ref: String, depth: Int, origin: Rect, c: Counter, parent: Node?, root: Boolean, pkg: String): Node? {
        if (c.n >= MAX_NODES) return null
        c.n++
        val r = Rect(); n.getBoundsInScreen(r)
        val rel = Rect(r.left - origin.left, r.top - origin.top, r.right - origin.left, r.bottom - origin.top)
        val cls = n.className?.toString().orEmpty()
        val simple = cls.substringAfterLast('.')
        val text = n.text?.toString().orEmpty().trim()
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
        val node = Node(ref, css, tag, role, simple, name, src, viewId, help, state, rel, n.isClickable || n.isEditable || n.isCheckable, )
        node.parent = parent; node.depth = depth
        var base = 0
        if (!n.isVisibleToUser) base -= 50
        if (rel.width() <= 0 || rel.height() <= 0) base -= 40
        if (!node.interactive && name.isEmpty()) base -= 10 else if (!node.interactive) base -= 5
        node.base = base
        if (depth < 40) {
            for (k in 0 until n.childCount) {
                val ch = n.getChild(k) ?: continue
                val cn = build(ch, "$ref.$k", depth + 1, origin, c, node, false, pkg) ?: break
                cn.index = node.children.size
                node.children.add(cn)
            }
        }
        return node
    }

    // ---- scoring ---------------------------------------------------------------------------------------------------

    private fun score(root: Node, terms: List<String>) {
        fun all(n: Node, f: (Node) -> Unit) { f(n); n.children.forEach { all(it, f) } }
        if (terms.isEmpty()) { all(root) { it.score = it.base } }
        else {
            all(root) { n ->
                val hay = listOf(n.name, n.aid, n.help).joinToString("\n").lowercase()
                n.matched = terms.any { hay.contains(it) }
                n.score = n.base + if (n.matched) 1020 else -20
            }
            fun up(n: Node): Boolean { var any = n.matched; for (ch in n.children) if (up(ch)) any = true; n.hasMatch = any; return any }
            up(root)
            all(root) { n ->
                if (n.hasMatch && !n.matched) n.score += 300
                val matchedKids = n.children.filter { it.matched }
                if (matchedKids.isNotEmpty()) for (ch in n.children) if (!ch.matched) {
                    ch.score += 100
                    // a text label right next to a matched interactive node is its caption: it takes the target's score
                    val adjacent = matchedKids.any { m -> m.interactive && kotlin.math.abs(m.index - ch.index) == 1 }
                    if (adjacent && ch.css == "text") ch.score = maxOf(ch.score, 1020 + ch.base)
                }
            }
        }
        fun sub(n: Node): Int { var m = n.score; for (ch in n.children) m = maxOf(m, sub(ch)); n.sub = m; return m }
        sub(root)
    }

    // ---- rendering -------------------------------------------------------------------------------------------------

    private fun esc(v: String) = v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private class Ctx(val pkg: String, val win: Int, val display: Int, val keepOn: Boolean, var level: Int)

    private fun attrsHtml(n: Node, cx: Ctx, isRoot: Boolean): String {
        val sb = StringBuilder()
        if (n.name.isNotEmpty()) sb.append(" data-name=\"").append(esc(n.name)).append('"')
        if (n.nameSrc == "res" && n.name.isNotEmpty()) sb.append(" data-name-src=\"res\"")
        if (cx.level < 3 && n.aid.isNotEmpty()) sb.append(" data-aid=\"").append(esc(n.aid)).append('"')
        sb.append(" data-role=\"").append(n.role).append('"')
        if (cx.level < 1) sb.append(" data-class=\"").append(n.cls).append('"')
        if (cx.level < 2) sb.append(" data-state=\"").append(n.state.joinToString(" ")).append('"')
        sb.append(" data-grap=\"phone:").append(cx.pkg).append('/').append(n.ref).append('"')
        if (cx.level < 1 && n.help.isNotEmpty()) sb.append(" data-help=\"").append(esc(n.help)).append('"')
        if (cx.level < 1 && cx.keepOn) sb.append(" data-keep-score=\"").append(n.score).append('"')
        if (isRoot || (cx.level < 1 && n.interactive)) sb.append(" data-win=\"").append(cx.win).append("\" data-display=\"").append(cx.display).append('"')
        return sb.toString()
    }

    private fun openHtml(n: Node, cx: Ctx, isRoot: Boolean): String {
        val cls = StringBuilder(n.css)
        if ("disabled" in n.state) cls.append(" disabled")
        if ("focused" in n.state) cls.append(" focused")
        if ("selected" in n.state) cls.append(" selected")
        val r = n.rect
        return "<${n.tag} class=\"$cls\"${attrsHtml(n, cx, isRoot)} style=\"left:${r.left}px;top:${r.top}px;width:${r.width()}px;height:${r.height()}px\">"
    }

    private fun marker(count: Int) = "<!--dropped $count elements (lowest score)-->"

    private fun countAll(n: Node): Int { var c = 1; for (ch in n.children) c += countAll(ch); return c }

    private fun renderHtml(n: Node, cx: Ctx, isRoot: Boolean, sb: StringBuilder) {
        sb.append(openHtml(n, cx, isRoot))
        var run = 0
        for (ch in n.children) {
            if (ch.dropped) { run += countAll(ch); continue }
            if (run > 0) { sb.append(marker(run)); run = 0 }
            renderHtml(ch, cx, false, sb)
        }
        if (run > 0) sb.append(marker(run))
        sb.append("</").append(n.tag).append('>')
    }

    private fun jsonNode(n: Node, cx: Ctx, isRoot: Boolean): JSONObject {
        val o = JSONObject().put("name", n.name)
        if (n.nameSrc == "res") o.put("nameSrc", "res")
        if (cx.level < 3 && n.aid.isNotEmpty()) o.put("aid", n.aid)
        o.put("role", n.role)
        if (cx.level < 1) o.put("class", n.cls)
        if (cx.level < 2) o.put("state", JSONArray(n.state))
        o.put("grap", "phone:${cx.pkg}/${n.ref}")
        if (cx.level < 1 && n.help.isNotEmpty()) o.put("help", n.help)
        if (cx.level < 1 && cx.keepOn) o.put("keepScore", n.score)
        o.put("bounds", JSONArray(listOf(n.rect.left, n.rect.top, n.rect.width(), n.rect.height())))
        if (isRoot) o.put("windowId", cx.win).put("displayId", cx.display)
        val kids = JSONArray()
        var run = 0
        for (ch in n.children) {
            if (ch.dropped) { run += countAll(ch); continue }
            if (run > 0) { kids.put(JSONObject().put("dropped", run)); run = 0 }
            kids.put(jsonNode(ch, cx, false))
        }
        if (run > 0) kids.put(JSONObject().put("dropped", run))
        if (kids.length() > 0) o.put("children", kids)
        return o
    }

    private fun page(root: Node, cx: Ctx, json: Boolean): String {
        if (json) return jsonNode(root, cx, true).toString()
        val sb = StringBuilder("<!doctype html><meta charset=\"utf-8\"><style>").append(SHARED_CSS).append("</style>")
        renderHtml(root, cx, true, sb)
        return sb.toString()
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
        val root = build(rootInfo, "0", 0, origin, counter, null, true, pkg)
            ?: return JSONObject().put("ok", false).put("error", "no_window").put("message", "The window has no readable tree.")
        val displayId = svc.displayOf(svc.allWindows().firstOrNull { it.id == rootInfo.windowId } ?: return JSONObject().put("ok", false).put("error", "no_window"))
        score(root, terms)
        val cx = Ctx(pkg, rootInfo.windowId, displayId, terms.isNotEmpty(), 0)

        val fullSize = page(root, cx, json).toByteArray().size
        val totalNodes = counter.n
        var dropped = 0
        var out = page(root, cx, json)
        var bytes = out.toByteArray().size
        if (bytes > budget) {
            val candidates = ArrayList<Node>()
            fun gather(n: Node) { for (ch in n.children) { if (!(terms.isNotEmpty() && ch.hasMatch)) candidates.add(ch); gather(ch) } }
            gather(root)
            // lowest subtree score first; ties: deepest, then the later (lower on screen) node
            candidates.sortWith(compareBy<Node>({ it.sub }, { -it.depth }, { -it.index }))
            fun ancestorDropped(n: Node): Boolean { var p = n.parent; while (p != null) { if (p.dropped) return true; p = p.parent }; return false }
            // Drop the first k candidates (lowest score first; a candidate under a dropped one is already gone) and measure
            // the real output: the smallest k that fits the budget, found by bisection (output only shrinks as k grows).
            fun apply(k: Int): Int {
                for (c in candidates) c.dropped = false
                for (idx in 0 until k) { val c = candidates[idx]; if (!ancestorDropped(c)) c.dropped = true }
                out = page(root, cx, json); bytes = out.toByteArray().size
                return bytes
            }
            var lo = 0; var hi = candidates.size
            if (apply(hi) > budget) { /* even everything droppable gone does not fit: attributes go next */ }
            else {
                while (lo < hi) { val mid = (lo + hi) / 2; if (apply(mid) <= budget) hi = mid else lo = mid + 1 }
                apply(lo)
            }
            if (bytes > budget) apply(candidates.size)
            dropped = candidates.filter { it.dropped && !ancestorDropped(it) }.sumOf { countAll(it) }
            // still too big with everything droppable gone: strip attributes, least important first
            var level = 0
            while (bytes > budget && level < 3) { level++; cx.level = level; out = page(root, cx, json); bytes = out.toByteArray().size }
        }
        val res = JSONObject().put("ok", true).put("format", if (json) "json" else "html").put("package", pkg)
            .put("windowId", cx.win).put("displayId", displayId).put("nodes", totalNodes).put("keptNodes", totalNodes - dropped)
            .put("droppedNodes", dropped).put("fullBytes", fullSize).put("bytes", bytes).put("budget", budget)
            .put("attrLevel", cx.level).put("truncated", bytes > budget)
        if (terms.isNotEmpty()) {
            fun cnt(n: Node, f: (Node) -> Boolean): Int { var c = if (f(n)) 1 else 0; for (ch in n.children) c += cnt(ch, f); return c }
            res.put("keep", JSONArray(terms)).put("matchedNodes", cnt(root) { it.matched }).put("protectedNodes", cnt(root) { it.hasMatch })
        }
        if (totalNodes <= 1) res.put("reason", EmptyTreeReason.reason(EmptyTreeReason.NO_CHILD_NODES))
        res.put(if (json) "tree" else "html", if (json) JSONObject(out) else out)
        return res
    }
}
