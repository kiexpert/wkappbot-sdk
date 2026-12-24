package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The page a11y_inspect answers with, built from a plain node tree (no Android types, so the JVM unit tests run it): scoring for `keep`,
 * HTML or JSON rendering, and the cut to `budget` bytes. Over budget, the output is a flat list of the nodes that say something (a name, an
 * action, a keep match) under the window node, best first: nameless wrapper panes are dropped, never the content inside them. Matches come
 * first, then named nodes, higher scores and what is higher on screen; as many as fit are kept, and the style block goes only when nothing else fits.
 */
object InspectPage {
    private const val SHARED_CSS = "body{margin:0;background:#fff;font:11px sans-serif}[data-grap]{position:fixed;box-sizing:border-box;overflow:hidden}" +
        "[data-name]::after{content:attr(data-name);display:block;padding:1px 3px;color:#222;text-align:left;white-space:nowrap;overflow:hidden}" +
        "[data-name-src=res]::after{color:#999;font-size:9px}button{font:inherit;text-align:left;padding:0;margin:0}.win{background:#fafafa}.btn{background:#e3eaff;border:1px solid #6b86e0;border-radius:4px}" +
        ".input{background:#fff;border:1px solid #333}.img{background:#ddd}.list{border:1px dashed #999}.li{border-bottom:1px solid #ddd}" +
        ".nav{background:#eee}.select{border:1px solid #333}.disabled{opacity:.5}.focused{outline:2px solid #e60}.selected{background:#ffe9a8}"

    class Node(
        val ref: String, val css: String, val tag: String, val role: String, val cls: String,
        val name: String, val nameSrc: String, val aid: String, val help: String,
        val state: List<String>, val rect: IntArray, val interactive: Boolean,
    ) {
        val children = ArrayList<Node>()
        var parent: Node? = null
        var index = 0
        var base = 0
        var score = 0
        var matched = false
        var hasMatch = false
        /** How many elements under this node the output leaves out. */
        var droppedCount = 0
        var shown: List<Node> = emptyList()
    }

    // ---- scoring ---------------------------------------------------------------------------------------------------

    fun score(root: Node, terms: List<String>) {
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
    }

    // ---- rendering -------------------------------------------------------------------------------------------------

    private fun esc(v: String) = v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    class Ctx(val pkg: String, val win: Int, val display: Int, val keepOn: Boolean, var level: Int = 0)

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
        return "<${n.tag} class=\"$cls\"${attrsHtml(n, cx, isRoot)} style=\"left:${r[0]}px;top:${r[1]}px;width:${r[2]}px;height:${r[3]}px\">"
    }

    private fun marker(count: Int) = "<!--dropped $count elements (lowest score)-->"

    private fun renderHtml(n: Node, cx: Ctx, isRoot: Boolean, sb: StringBuilder) {
        sb.append(openHtml(n, cx, isRoot))
        for (ch in n.shown) renderHtml(ch, cx, false, sb)
        if (n.droppedCount > 0) sb.append(marker(n.droppedCount))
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
        o.put("bounds", JSONArray(n.rect.toList()))
        if (isRoot) o.put("windowId", cx.win).put("displayId", cx.display)
        val kids = JSONArray()
        for (ch in n.shown) kids.put(jsonNode(ch, cx, false))
        if (n.droppedCount > 0) kids.put(JSONObject().put("dropped", n.droppedCount))
        if (kids.length() > 0) o.put("children", kids)
        return o
    }

    private fun page(root: Node, cx: Ctx, json: Boolean, style: Boolean): String {
        if (json) return jsonNode(root, cx, true).toString()
        val sb = StringBuilder("<!doctype html><meta charset=\"utf-8\">")
        if (style) sb.append("<style>").append(SHARED_CSS).append("</style>")
        renderHtml(root, cx, true, sb)
        return sb.toString()
    }

    class Out(val text: String, val bytes: Int, val fullBytes: Int, val keptNodes: Int, val droppedNodes: Int, val level: Int,
              val truncated: Boolean)

    /** Renders [root] (already scored) within [budget] bytes; `bytes <= budget` unless even the window node alone does not fit. */
    fun fit(root: Node, cx: Ctx, json: Boolean, budget: Int): Out {
        val order = ArrayList<Node>() // document order
        fun gather(n: Node) { for (ch in n.children) { order.add(ch); gather(ch) } }
        gather(root)
        val total = order.size + 1
        fun whole(n: Node) { n.shown = n.children; n.droppedCount = 0; n.children.forEach { whole(it) } }
        whole(root)
        var style = true
        fun render(): String = page(root, cx, json, style)
        var out = render()
        val fullSize = out.toByteArray().size
        if (fullSize <= budget) return Out(out, fullSize, fullSize, total, 0, cx.level, false)

        val content = order.filter { it.matched || it.interactive || it.name.isNotEmpty() }
            .sortedWith(compareBy<Node>({ !it.matched }, { it.name.isEmpty() }, { -it.score })) // stable: document order breaks ties
        var kept = 0
        fun apply(k: Int): Int {
            val chosen = content.take(k).toHashSet()
            order.forEach { it.shown = emptyList(); it.droppedCount = 0 }
            root.shown = order.filter { it in chosen }
            root.droppedCount = order.size - chosen.size
            kept = chosen.size + 1
            out = render()
            return out.toByteArray().size
        }
        fun largestFit(): Boolean {
            if (apply(0) > budget) return false
            var lo = 0; var hi = content.size
            while (lo < hi) { val mid = (lo + hi + 1) / 2; if (apply(mid) <= budget) lo = mid else hi = mid - 1 }
            apply(lo)
            return true
        }
        // Fewer attributes buy more content: class/help/score first, then state, on small budgets.
        cx.level = if (budget < 4000) 2 else 1
        var fits = largestFit()
        while (!fits && cx.level < 3) { cx.level++; fits = largestFit() }
        if (!fits) { style = false; fits = largestFit() }
        if (!fits) apply(0)
        val bytes = out.toByteArray().size
        return Out(out, bytes, fullSize, kept, total - kept, cx.level, bytes > budget)
    }

    fun count(n: Node, f: (Node) -> Boolean): Int { var c = if (f(n)) 1 else 0; for (ch in n.children) c += count(ch, f); return c }
}
