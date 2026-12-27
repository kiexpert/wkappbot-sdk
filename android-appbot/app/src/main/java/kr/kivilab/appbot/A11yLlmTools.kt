package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility tools shaped for an LLM client (owner order 2026-12-11): any window of any app (not only the active one),
 * a stable ref for every node the client has read, a compact one-line-per-node tree, every action ending on a settled
 * screen with the change it caused, a real gesture (tap, long press, swipe), wait and scroll-to, and one shared click ladder.
 *
 * Additive on purpose: AppBotA11yService and the signed core keep their behaviour. The core's a11y_tree / a11y_find /
 * a11y_click / a11y_type / a11y_scroll are answered here only when the call carries one of the new arguments
 * (package, windowId, ref, nth, exact, compact); otherwise [call] returns null and the core answers as before.
 *
 * Safety is the existing MCP bearer token plus: no password field's text is ever read, taps and swipes stay inside the
 * display, and every refusal says why. a11y_type does type into a password field it is aimed at; what it typed there is
 * never written to a flow or a log.
 *
 * A node ref is its child-index path from the window root ("0" is the root, "0.3.1" its 4th child's 2nd child). It names
 * a position in the tree the client just read, so it can go stale: an action on a ref whose node no longer exists
 * answers stale_ref, never a different node.
 */
object A11yLlmTools {
    private fun s(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun i(desc: String) = JSONObject().put("type", "integer").put("description", desc)
    private fun b(desc: String) = JSONObject().put("type", "boolean").put("description", desc)

    private fun target() = JSONObject()
        .put("package", s("Package of the window to use; default: the topmost application window that is not AppBot's own"))
        .put("windowId", i("Exact accessibility window id (from a snapshot); with package, both must name the same window or the call is refused (window_package_mismatch)"))
        .put("displayId", i("Display to look on (0 = phone screen, others = DeX/external); with package, the window of that package on that display"))

    private fun windowOnlyProp() = b("With windowId: capture that window alone instead of cropping the display (default false). Android 14+ and the owner's opt-in in the app; otherwise refused")

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("a11y_snapshot", "Read one window as a compact tree: one line per labelled or actionable node, \"<ref> <Class> \\\"text\\\" desc=... id=... flags [l,t,r,b]\". Refs address nodes in a11y_click / a11y_type / a11y_tap / a11y_scroll. Flags: c click, L longclick, e editable, s scrollable, chk=1/0, sel, foc, dis, pw (password text is never returned).",
            target().put("compact", b("default true; false = nested JSON with refs and non-default state fields only"))
                .put("maxNodes", i("default 400, max 1500"))),
        Triple("a11y_tap", "Tap with a real gesture at the centre of a node (ref) or at x,y screen pixels. With windowId or package, the gesture is sent only while that window is on top at the point (else window_covered). Returns the settled screen change.",
            target().put("ref", s("Node ref from a snapshot")).put("x", i("Screen x")).put("y", i("Screen y"))),
        Triple("a11y_long_press", "Long press a node (ref) or x,y. With windowId or package, the gesture is sent only while that window is on top at the point (else window_covered). Returns the settled screen change.",
            target().put("ref", s("Node ref from a snapshot")).put("x", i("Screen x")).put("y", i("Screen y"))),
        Triple("a11y_swipe", "Swipe with a real gesture: x1,y1 to x2,y2, or direction (up|down|left|right = the way the finger moves) inside a node (ref) or the whole screen. With windowId or package, the gesture is sent only while that window is on top at the start point (else window_covered). Returns the settled screen change.",
            target().put("x1", i("Start x")).put("y1", i("Start y")).put("x2", i("End x")).put("y2", i("End y"))
                .put("direction", s("up|down|left|right")).put("ref", s("Node to swipe inside"))
                .put("durationMs", i("50..3000, default 300"))),
        Triple("a11y_wait", "Wait until a text/desc/id appears (or, with gone=true, disappears) in a window. Returns found and the wait time.",
            target().put("text", s("Case-insensitive substring of text, content description or view id"))
                .put("gone", b("true = wait for it to disappear")).put("timeoutMs", i("default 5000, max 20000"))),
        Triple("a11y_scroll_to", "Scroll a container (ref, default: the first scrollable) until a node with the text is visible; returns its ref.",
            target().put("text", s("Case-insensitive substring of text, content description or view id"))
                .put("container", s("Ref of the scrollable container")).put("maxScrolls", i("default 12, max 30"))),
        Triple("a11y_screenshot", "Screenshot of the whole screen as a PNG image (long edge at most 1280 px) so a client can confirm visually what an action did. Android 11+; Android blanks secure windows. Needs the screenshot capability of the accessibility service. With windowId, the window's area of the display is cut out, so anything on top of it is included; windowOnly=true captures only that window's own pixels (Android 14+, needs a switch only the phone owner can turn on; sensitive or secure windows are refused).",
            JSONObject().put("maxEdge", i("Long edge in pixels, 64..1280, default 1280"))
                .put("displayId", i("Display to capture (default 0, the phone screen; DeX/external displays have other ids)"))
                .put("windowId", i("Crop to this window's bounds (from a snapshot or a11y_windows); its display is used"))
                .put("windowOnly", windowOnlyProp())),
        Triple("a11y_ocr", "Read the text drawn on the screen (or one window) with the on-device OCR: for windows that draw their own pixels (games, video, canvas) and expose no accessibility nodes. Returns lines with the text, the screen centre x,y to pass to a11y_tap and the box; the answer carries a `via` field naming the recogniser. Runs offline on the phone: the screenshot is processed there and never sent; the recognised text is returned only to the client that called this tool, and nothing is stored. Android 11+.",
            JSONObject().put("lang", s("korean (default; reads Korean and Latin) | latin"))
                .put("displayId", i("Display to capture (default 0)"))
                .put("windowId", i("Crop to this window's bounds (from a snapshot or a11y_windows)"))),
        Triple("a11y_inspect", "Render one window as an HTML page that looks like the screen (or the same pruned JSON): each kept node is an absolutely positioned element with its facts in data-* attributes (data-name, data-aid, data-role, data-state, data-grap = phone:<package>/<ref>, data-win, data-display). keep steers which nodes survive the byte budget; the lowest-scored subtrees go first, each leaving one marker comment.",
            target().also { t -> A11yInspect.PROPS.keys().forEach { k -> if (!t.has(k)) t.put(k, A11yInspect.PROPS.get(k)) } }),
        Triple("a11y_select", "Select text in an input: all=true, or start and end (character offsets). The input is the node ref, else the focused input, else the first visible one.",
            target().put("ref", s("Node ref of the input")).put("all", b("select the whole text")).put("start", i("Selection start")).put("end", i("Selection end"))),
        Triple("a11y_copy", "Copy the current selection of an input to the clipboard (ACTION_COPY). Select first with a11y_select.",
            target().put("ref", s("Node ref of the input"))),
        Triple("a11y_cut", "Cut the current selection of an input to the clipboard (ACTION_CUT).",
            target().put("ref", s("Node ref of the input"))),
        Triple("a11y_paste", "Paste the clipboard into an input at its cursor (ACTION_PASTE).",
            target().put("ref", s("Node ref of the input"))),
        Triple("a11y_history", "Read a chat's past messages without typing or tapping: read the visible messages, scroll UP one page at a time (accessibility scroll), dedupe, stop when no new message appears, maxPages is reached or the scroll fails. Returns messages oldest first and a VIA line (a11y). Panes without text nodes answer reason no_text_nodes (they need the OCR rung).",
            target().put("maxPages", i("Pages to read at most (default 8, max 30)"))),
        Triple("ime_action", "Press the focused input's IME action (search / send / done) with ACTION_IME_ENTER (Android 11+). Returns the settled screen change.", JSONObject())
    )
    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()
    val DESTRUCTIVE: Set<String> = setOf("a11y_tap", "a11y_long_press", "a11y_swipe", "a11y_scroll_to", "ime_action", "a11y_copy", "a11y_cut", "a11y_paste")
    val READ_ONLY: Set<String> = setOf("a11y_snapshot", "a11y_wait", "a11y_screenshot", "a11y_inspect", "a11y_ocr")

    /** New optional arguments added to the core's own tools (schema only; the core still answers calls that lack them). */
    private val EXTENDED_PROPS: Map<String, JSONObject> = mapOf(
        "a11y_tree" to target().put("compact", b("Compact one-line-per-node lines with refs")),
        "a11y_find" to target().put("exact", b("Match text/desc/id exactly instead of by substring")),
        "a11y_click" to target().put("ref", s("Node ref from a11y_snapshot: click exactly that node"))
            .put("nth", i("0-based index among the matches")).put("exact", b("Exact match instead of substring")),
        "a11y_type" to target().put("ref", s("Node ref of the input to type into")),
        "a11y_scroll" to target().put("ref", s("Ref of the container to scroll")),
        "a11y_screenshot" to JSONObject().put("windowOnly", windowOnlyProp()),
        "saf_read" to JSONObject().put("offset", i("Byte offset to start at (default 0); continue at the previous answer's nextOffset while truncated is true"))
            .put("length", i("Bytes to read, 4..262144 (default 262144)"))
    )

    /** Adds the new optional arguments to the core's own tool entries (it supplies the list); nothing is removed. */
    fun extendSchemas(tools: JSONArray) {
        for (n in 0 until tools.length()) {
            val t = tools.optJSONObject(n) ?: continue
            val extra = EXTENDED_PROPS[t.optString("name")] ?: continue
            val schema = t.optJSONObject("inputSchema") ?: JSONObject().also { t.put("inputSchema", it.put("type", "object")) }
            val props = schema.optJSONObject("properties") ?: JSONObject().also { schema.put("properties", it) }
            for (k in extra.keys()) if (!props.has(k)) props.put(k, extra.get(k))
        }
    }

    // ---- settle: wait until the screen has been quiet -------------------------------------------------------------

    @Volatile private var lastEventAt = 0L

    /** Called from AppBotA11yService.onAccessibilityEvent for every event. */
    fun noteEvent() { lastEventAt = SystemClock.uptimeMillis() }

    /** Waits for ~300 ms without an accessibility event, at most 2 s after the action. Returns the time waited. */
    private fun settle(quietMs: Long = 300, capMs: Long = 2000): Long {
        val t0 = SystemClock.uptimeMillis()
        Thread.sleep(100) // the action's own events arrive a beat later
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now - lastEventAt >= quietMs || now - t0 >= capMs) return now - t0
            Thread.sleep(50)
        }
    }

    // ---- results ---------------------------------------------------------------------------------------------------

    internal fun err(code: String, message: String) = JSONObject().put("ok", false).put("error", code).put("message", message)

    private fun argStr(a: JSONObject, k: String): String? = a.optString(k, "").takeIf { it.isNotBlank() }
    private fun argInt(a: JSONObject, k: String): Int? = if (a.has(k) && !a.isNull(k)) (a.opt(k) as? Number)?.toInt() else null

    // ---- windows ---------------------------------------------------------------------------------------------------

    /**
     * The window to act on: exact id, else package (on [displayId] when given), else the topmost application window
     * that is not AppBot's own, on [displayId] when given or on any display. Never just the focused window, so an
     * unfocused DeX / split / freeform window is reachable. An id whose window belongs to another package than
     * [pkg] resolves to nothing.
     */
    internal fun resolveRoot(svc: AppBotA11yService, pkg: String?, windowId: Int?, displayId: Int? = null): AccessibilityNodeInfo? {
        if (windowId != null) {
            for (w in svc.allWindows()) if (w.id == windowId) {
                if (displayId != null && svc.displayOf(w) != displayId) return null
                return w.root?.takeUnless { TapTarget.packagesDisagree(pkg, it.packageName?.toString()) }
            }
            return null
        }
        val pool = if (displayId != null) svc.windowsOfDisplay(displayId) else svc.allWindows()
        if (pkg != null) {
            if (displayId == null) return svc.rootOfPackage(pkg)
            for (w in pool) { val r = w.root ?: continue; if (r.packageName?.toString() == pkg) return r }
            return null
        }
        val apps = pool.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedByDescending { it.layer }
        for (w in apps) {
            val r = w.root ?: continue
            if (r.packageName?.toString() != svc.packageName) return r
        }
        for (w in apps) w.root?.let { return it }
        return if (displayId == null) svc.rootInActiveWindow else null
    }

    // ---- tree walk -------------------------------------------------------------------------------------------------

    /** Depth-first walk; [visit] gets (ref, node) and returns false to stop. Returns true when the budget ended it. */
    private fun walk(root: AccessibilityNodeInfo, budget: Int, visit: (String, AccessibilityNodeInfo) -> Boolean): Boolean {
        var left = budget
        var stopped = false
        var truncated = false
        fun go(n: AccessibilityNodeInfo, ref: String, depth: Int) {
            if (stopped || truncated) return
            if (left <= 0) { truncated = true; return }
            left--
            if (!visit(ref, n)) { stopped = true; return }
            if (depth >= 40) return
            for (idx in 0 until n.childCount) {
                val c = n.getChild(idx) ?: continue
                go(c, "$ref.$idx", depth + 1)
                if (stopped || truncated) return
            }
        }
        go(root, "0", 0)
        return truncated
    }

    private fun nodeAt(root: AccessibilityNodeInfo, ref: String): AccessibilityNodeInfo? {
        val parts = ref.trim().split('.')
        if (parts.isEmpty() || parts[0] != "0") return null
        var n: AccessibilityNodeInfo = root
        for (k in 1 until parts.size) {
            val idx = parts[k].toIntOrNull() ?: return null
            if (idx < 0 || idx >= n.childCount) return null
            n = n.getChild(idx) ?: return null
        }
        return n
    }

    private fun clip(t: String, max: Int = 80): String =
        (if (t.length > max) t.substring(0, max) + "..." else t).replace('\n', ' ').replace('"', '\'')

    private fun role(n: AccessibilityNodeInfo): String = n.className?.toString()?.substringAfterLast('.')?.ifBlank { null } ?: "View"

    private fun flags(n: AccessibilityNodeInfo): String {
        val f = ArrayList<String>()
        if (n.isClickable) f.add("c")
        if (n.isLongClickable) f.add("L")
        if (n.isEditable) f.add("e")
        if (n.isScrollable) f.add("s")
        if (n.isCheckable) f.add(if (n.isChecked) "chk=1" else "chk=0")
        if (n.isSelected) f.add("sel")
        if (n.isFocused) f.add("foc")
        if (!n.isEnabled) f.add("dis")
        if (n.isPassword) f.add("pw")
        return f.joinToString(" ")
    }

    private fun boundsOf(n: AccessibilityNodeInfo): Rect = Rect().also { n.getBoundsInScreen(it) }

    /** One line for a labelled or actionable, visible node; null for the rest. Text is what Android exposes for the node. */
    private fun compactLine(ref: String, n: AccessibilityNodeInfo): String? {
        val pw = n.isPassword
        val text = n.text?.toString().orEmpty().trim()
        val desc = n.contentDescription?.toString().orEmpty().trim()
        val actionable = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable
        val nb = boundsOf(n)
        val wb = Rect().also { r -> runCatching { n.window?.getBoundsInScreen(r) } }
        if (!CompactKeep.keep(n.isVisibleToUser, text.isNotEmpty() || desc.isNotEmpty(), actionable || pw,
                intArrayOf(nb.left, nb.top, nb.right, nb.bottom), intArrayOf(wb.left, wb.top, wb.right, wb.bottom))) return null
        val sb = StringBuilder(ref).append(' ').append(role(n))
        if (text.isNotEmpty()) sb.append(" \"").append(clip(text)).append('"')
        if (desc.isNotEmpty() && desc != text) sb.append(" desc=\"").append(clip(desc)).append('"')
        val id = n.viewIdResourceName?.substringAfter(":id/", "").orEmpty()
        if (id.isNotEmpty()) sb.append(" id=").append(id)
        val fl = flags(n)
        if (fl.isNotEmpty()) sb.append(' ').append(fl)
        val r = boundsOf(n)
        sb.append(" [").append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append(']')
        return sb.toString()
    }

    private class Snap(val pkg: String, val windowId: Int, val lines: List<String>, val truncated: Boolean)

    private fun snapshotLines(root: AccessibilityNodeInfo, maxNodes: Int): Snap {
        val lines = ArrayList<String>()
        val truncated = walk(root, 2500) { ref, n ->
            compactLine(ref, n)?.let { lines.add(it) }
            lines.size < maxNodes
        }
        return Snap(root.packageName?.toString().orEmpty(), root.windowId, lines, truncated || lines.size >= maxNodes)
    }

    /** What a walk of the window finds, for the empty-tree reason (only computed when a read came back empty). */
    private fun countFacts(root: AccessibilityNodeInfo): EmptyTreeReason.Facts {
        var total = 0; var visible = 0; var useful = 0
        walk(root, 2500) { _, n ->
            total++
            if (n.isVisibleToUser) visible++
            if (!n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank() || n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable) useful++
            true
        }
        return EmptyTreeReason.Facts(total, visible, useful)
    }

    /** Nested JSON with refs and only the state that differs from the default. */
    private fun jsonNode(ref: String, n: AccessibilityNodeInfo, depth: Int, left: IntArray): JSONObject {
        left[0]--
        val o = JSONObject().put("ref", ref).put("class", role(n))
        n.text?.toString()?.takeIf { it.isNotEmpty() }?.let { o.put("text", it) }
        n.contentDescription?.toString()?.takeIf { it.isNotEmpty() }?.let { o.put("desc", it) }
        n.viewIdResourceName?.takeIf { it.isNotEmpty() }?.let { o.put("id", it) }
        if (n.isClickable) o.put("clickable", true)
        if (n.isLongClickable) o.put("longClickable", true)
        if (n.isEditable) o.put("editable", true)
        if (n.isScrollable) o.put("scrollable", true)
        if (n.isCheckable) o.put("checked", n.isChecked)
        if (n.isSelected) o.put("selected", true)
        if (n.isFocused) o.put("focused", true)
        if (!n.isEnabled) o.put("enabled", false)
        if (n.isPassword) o.put("password", true)
        val r = boundsOf(n)
        o.put("bounds", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
        if (depth < 40 && n.childCount > 0) {
            val kids = JSONArray()
            for (idx in 0 until n.childCount) {
                if (left[0] <= 0) { o.put("truncated", true); break }
                val c = n.getChild(idx) ?: continue
                kids.put(jsonNode("$ref.$idx", c, depth + 1, left))
            }
            if (kids.length() > 0) o.put("children", kids)
        }
        return o
    }

    // ---- matching --------------------------------------------------------------------------------------------------

    /** A password field, also while its text is shown, and a field whose id or hint names a secret. */
    private fun secretNode(n: AccessibilityNodeInfo): Boolean {
        val kind = n.inputType and (android.text.InputType.TYPE_MASK_CLASS or android.text.InputType.TYPE_MASK_VARIATION)
        return n.isPassword || kind in setOf(0x81, 0x91, 0xe1, 0x12) || n.isEditable &&
            FlowFormat.secretName(n.viewIdResourceName.orEmpty().substringAfter(":id/") + " " + n.hintText?.toString().orEmpty())
    }

    private fun usable(s: String?) = s?.takeIf { it.isNotBlank() && '\n' !in it && '#' !in it }
    private fun idOf(n: AccessibilityNodeInfo) = usable(n.viewIdResourceName?.substringAfter(":id/"))
    private fun descOf(n: AccessibilityNodeInfo) = usable(n.contentDescription?.toString())
    private fun textOf(n: AccessibilityNodeInfo) = usable(n.text?.toString()?.takeIf { !n.isEditable && !n.isPassword })

    /** What a person would read on it. */
    private fun labelOf(n: AccessibilityNodeInfo) = descOf(n) ?: textOf(n)

    private fun named(root: AccessibilityNodeInfo, name: String, editable: Boolean): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        walk(root, 2500) { _, n ->
            if (n.isVisibleToUser && (!editable || n.isEditable) && matches(n, name, true)) out.add(n)
            out.size < 3
        }
        return out
    }

    /**
     * What a click, type or scroll-to call is about to aim at, read before it runs: {package, name, password}, or
     * {why} when it could not be found by name again.
     */
    internal fun describe(svc: AppBotA11yService, tool: String, a: JSONObject): JSONObject? {
        val root = resolveRoot(svc, argStr(a, "package"), argInt(a, "windowId"), argInt(a, "displayId")) ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (tool == "ime_type") return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?.let { JSONObject().put("package", pkg).put("password", secretNode(it)) }
        if (tool == "a11y_scroll_to") return JSONObject().put("package", pkg).put("name", a.optString("text"))
        val editable = tool == "a11y_type"
        val ref = argStr(a, "ref")
        val node = if (ref != null) nodeAt(root, ref) else if (editable) {
            val q = argStr(a, "target")
            var found: AccessibilityNodeInfo? = null
            walk(root, 2500) { _, n ->
                if (n.isEditable && n.isVisibleToUser && (q == null || matches(n, q, a.optBoolean("exact", false)))) found = n
                found == null
            }
            found
        } else argStr(a, "query")?.let { q ->
            findMatches(root, q, a.optBoolean("exact", false), 200).getOrNull((argInt(a, "nth") ?: 0).coerceAtLeast(0))?.second
        }
        node ?: return null
        val out = JSONObject().put("package", pkg).put("password", secretNode(node))
        // the resource id first: it survives another language and a changed counter. It must name one thing only.
        val candidates = listOfNotNull(idOf(node), descOf(node), textOf(node))
        if (candidates.isEmpty()) return out.put("why", "its target has no text, description or id")
        val name = candidates.firstOrNull { named(root, it, editable).size == 1 }
            ?: return out.put("why", "several things on that screen are called \"${labelOf(node) ?: candidates[0]}\"")
        return out.put("name", name).put("label", labelOf(node).orEmpty())
    }

    /** null when [name] is on [pkg]'s screen, else a short list of what can be pressed or typed into there. */
    internal fun missing(svc: AppBotA11yService, pkg: String, name: String, editable: Boolean): String? {
        val root = resolveRoot(svc, pkg, null) ?: return "$pkg is not on the screen"
        val matching = named(root, name, editable).size
        if (matching == 1) return null
        if (matching > 1) return "several things are called \"$name\""
        val there = mutableListOf<String>()
        walk(root, 1500) { _, n ->
            if (n.isVisibleToUser && (n.isClickable || n.isEditable)) (labelOf(n) ?: idOf(n))?.let { there.add(it.take(30)) }
            there.size < 12
        }
        return "on screen: " + there.joinToString(", ").ifEmpty { "nothing with a name" }
    }

    private fun matches(n: AccessibilityNodeInfo, q: String, exact: Boolean): Boolean {
        val text = n.text?.toString().orEmpty()
        val desc = n.contentDescription?.toString().orEmpty()
        val id = n.viewIdResourceName.orEmpty()
        return if (exact) text.equals(q, true) || desc.equals(q, true) || id.equals(q, true) ||
            id.substringAfter(":id/").equals(q, true)
        else text.contains(q, true) || desc.contains(q, true) || id.contains(q, true)
    }

    private fun findMatches(root: AccessibilityNodeInfo, q: String, exact: Boolean, limit: Int, confineToRoot: Boolean = false): List<Pair<String, AccessibilityNodeInfo>> {
        val out = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        walk(root, 2500) { ref, n ->
            val belongsToRoot = !confineToRoot || (n.windowId == root.windowId &&
                n.packageName?.toString() == root.packageName?.toString() && !n.isPassword)
            if (belongsToRoot && n.isVisibleToUser && matches(n, q, exact)) out.add(ref to n)
            out.size < limit
        }
        return out
    }

    // ---- gestures --------------------------------------------------------------------------------------------------

    /** False while a11y_config.xml keeps canPerformGestures="false" (the shipped default): coordinate gestures are unavailable then. */
    private fun gesturesEnabled(svc: AccessibilityService): Boolean =
        (svc.serviceInfo?.capabilities ?: 0) and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0

    private fun gesturesDisabledError() = err("gestures_disabled",
        "Coordinate gestures are switched off in this build (canPerformGestures=false). Use a11y_click with a ref, or a11y_scroll.")

    private fun runGesture(svc: AccessibilityService, path: Path, durationMs: Long, displayId: Int = 0): Boolean {
        val done = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val cb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { done.set(true); latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }
        val builder = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
        if (displayId != 0) {
            // Without setDisplayId the stroke would land on the default display: send nothing instead.
            if (Build.VERSION.SDK_INT < 30) return false
            builder.setDisplayId(displayId)
        }
        val g = builder.build()
        if (!svc.dispatchGesture(g, cb, null)) return false
        latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
        return done.get()
    }

    private fun tapAt(svc: AccessibilityService, x: Float, y: Float, displayId: Int = 0): Boolean =
        runGesture(svc, Path().apply { moveTo(x, y) }, 50, displayId)

    /** The window a named call resolved: its identity, the display its coordinates are on and that display's real size. */
    private class Aim(val windowId: Int, val pkg: String?, val display: Int, val width: Int, val height: Int) {
        fun holds(x: Int, y: Int) = TapTarget.onDisplay(x, y, width, height)
    }

    /** The real size of [displayId], or null when Android does not say. */
    @Suppress("DEPRECATION")
    private fun displaySize(svc: AccessibilityService, displayId: Int): Point? {
        val display = (svc.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(displayId) ?: return null
        val size = Point()
        display.getRealSize(size)
        return size.takeIf { it.x > 0 && it.y > 0 }
    }

    /** Where [root]'s window is now; null when the window or its display cannot be read. */
    private fun aimAt(svc: AppBotA11yService, root: AccessibilityNodeInfo): Aim? {
        val window = svc.allWindows().firstOrNull { it.id == root.windowId } ?: return null
        val display = svc.displayOf(window)
        val size = displaySize(svc, display) ?: return null
        return Aim(root.windowId, root.packageName?.toString(), display, size.x, size.y)
    }

    /**
     * The last check before a named call's gesture: reads the window, its root, package and display again, and
     * answers null only when they are still what was resolved and that window is on top at (x,y). See [TapTarget].
     */
    private fun gestureRefusal(svc: AppBotA11yService, aim: Aim, pkg: String?, x: Int, y: Int): JSONObject? {
        if (!TapTarget.canDispatch(aim.display, Build.VERSION.SDK_INT)) return err(TapTarget.UNSUPPORTED, TapTarget.UNSUPPORTED_MESSAGE)
        val window = svc.allWindows().firstOrNull { it.id == aim.windowId } ?: return coveredError()
        val root = window.root?.takeIf { it.refresh() && it.windowId == aim.windowId } ?: return coveredError()
        val nowPkg = root.packageName?.toString()
        if (!TapTarget.sameTarget(pkg, aim.pkg, nowPkg, aim.display, svc.displayOf(window))) return coveredError()
        val windows = svc.windowsOfDisplay(aim.display).map { w ->
            val r = Rect().also { w.getBoundsInScreen(it) }
            TapWindow(w.id, w.layer, r.left, r.top, r.right, r.bottom)
        }
        return if (TapTarget.allows(windows, x, y, aim.windowId, pkg, nowPkg)) null else coveredError()
    }

    private fun coveredError() = err(TapTarget.COVERED, TapTarget.COVERED_MESSAGE)

    private fun inDisplay(svc: AccessibilityService, x: Int, y: Int): Boolean {
        val m = svc.resources.displayMetrics
        return x in 0 until m.widthPixels && y in 0 until m.heightPixels
    }

    /**
     * The one click ladder (the same rungs clickSkipAd uses): the node, its clickable ancestor, the smallest clickable
     * container holding the node's centre, then a real tap at the centre. Returns the rung that worked, or null.
     * With [targeted] (the caller named a window or package) the real tap is sent only into [root]'s own window;
     * otherwise nothing is tapped and the answer carries the refusal.
     */
    private fun press(svc: AppBotA11yService, root: AccessibilityNodeInfo, hit: AccessibilityNodeInfo, targeted: Boolean, pkg: String?): Press? {
        if (hit.isClickable && hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return Press("node")
        var p = hit.parent
        var hops = 0
        while (p != null && hops < 12) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return Press("ancestor")
            p = p.parent; hops++
        }
        val r = boundsOf(hit)
        if (r.isEmpty) return null
        val cx = r.centerX(); val cy = r.centerY()
        val best = arrayOfNulls<AccessibilityNodeInfo>(1)
        var bestArea = Long.MAX_VALUE
        walk(root, 2500) { _, n ->
            if (n.isClickable && n.isVisibleToUser) {
                val bb = boundsOf(n)
                val area = bb.width().toLong() * bb.height().toLong()
                if (bb.contains(cx, cy) && area < bestArea) { best[0] = n; bestArea = area }
            }
            true
        }
        if (best[0]?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return Press("bounds")
        var display = 0
        if (targeted) {
            val aim = aimAt(svc, root) ?: return Press("", coveredError())
            if (!aim.holds(cx, cy)) return null
            gestureRefusal(svc, aim, pkg, cx, cy)?.let { return Press("", it) }
            display = aim.display
        } else if (!inDisplay(svc, cx, cy)) return null
        return if (tapAt(svc, cx.toFloat(), cy.toFloat(), display)) Press("gesture") else null
    }

    /** A click's outcome: the rung that worked, or why the gesture rung was not allowed. */
    private class Press(val how: String, val refusal: JSONObject? = null)

    // ---- action result: settle, then what changed --------------------------------------------------------------------

    private class Before(val pkg: String, val windowId: Int, val lines: List<String>)

    private fun before(root: AccessibilityNodeInfo?): Before? =
        root?.let { r -> snapshotLines(r, 400).let { Before(it.pkg, it.windowId, it.lines) } }

    /** Waits for the screen to settle and reports the change: a diff on the same window, the new compact tree otherwise. */
    private fun after(svc: AppBotA11yService, pkg: String?, windowId: Int?, displayId: Int?, was: Before?, how: String): JSONObject {
        val waited = settle()
        val out = JSONObject().put("ok", true).put("performed", how).put("settledMs", waited)
        var root = resolveRoot(svc, pkg, windowId, displayId)
        if (root == null) return out.put("screen", JSONObject.NULL).put("note", "no readable window after the action")
        var now = snapshotLines(root, 400)
        // A transition can start after the event lull settle() saw: while the screen still equals the "before"
        // read, look again for up to 1.5 s before reporting changed:false.
        if (was != null) {
            val t1 = SystemClock.uptimeMillis()
            while (was.pkg == now.pkg && was.windowId == now.windowId && !SnapshotDiff.of(was.lines, now.lines).changed &&
                SystemClock.uptimeMillis() - t1 < 1500) {
                Thread.sleep(150)
                val r2 = resolveRoot(svc, pkg, windowId, displayId) ?: break
                root = r2; now = snapshotLines(r2, 400)
            }
        }
        out.put("screen", JSONObject().put("package", now.pkg).put("windowId", now.windowId))
        val sameWindow = was != null && was.pkg == now.pkg && was.windowId == now.windowId
        if (sameWindow) {
            val diff = SnapshotDiff.of(was!!.lines, now.lines)
            val added = diff.added
            val removed = diff.removed
            out.put("changed", diff.changed).put("moved", diff.moved)
            out.put("added", JSONArray(added.take(30))).put("removed", JSONArray(removed.take(30)))
            // Unchanged means unchanged in the node tree: content drawn without nodes can still have moved.
            if (!diff.changed) out.put("note", "no change in the node tree; a screen drawn without nodes may still have moved: check with a11y_ocr")
            if (added.size > 30 || removed.size > 30) out.put("diffTruncated", true)
        } else {
            out.put("changed", true).put("windowChanged", true)
            out.put("lines", JSONArray(now.lines.take(120)))
            if (now.lines.size > 120 || now.truncated) out.put("truncated", true)
        }
        return out
    }

    // ---- handlers --------------------------------------------------------------------------------------------------

    private fun needService(): AppBotA11yService? = AppBotA11yService.instance

    private fun snapshot(svc: AppBotA11yService, a: JSONObject, defaultCompact: Boolean): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val root = resolveRoot(svc, pkg, win, disp)
            // a covered app: only a bare package request may be answered from the kept tree, never a named window or display
            ?: return (if (pkg != null && win == null && disp == null) CoveredTrees.answer(svc, pkg) else null)
                ?: err("no_window", "No readable window for that package or windowId: the app is not on screen (Android only exposes windows that are visible); use split screen, open it on an empty second display (app_launch with displayId), or ask the phone owner to bring it up. This tool never launches apps by itself.")
        remember(svc, root)
        val obtained = CoveredTrees.obtained(svc, root.windowId)
        val max = (argInt(a, "maxNodes") ?: 400).coerceIn(1, 1500)
        val compact = if (a.has("compact")) a.optBoolean("compact", defaultCompact) else defaultCompact
        if (compact) {
            val snap = snapshotLines(root, max)
            val out = JSONObject().put("ok", true).put("package", snap.pkg).put("windowId", snap.windowId)
                .putOpt("obtained", obtained).put("nodes", snap.lines.size).put("truncated", snap.truncated).put("lines", JSONArray(snap.lines))
            // an empty read says why instead of looking like a broken tool
            if (snap.lines.isEmpty()) EmptyTreeReason.of(countFacts(root))?.let { out.put("reason", EmptyTreeReason.reason(it)) }
            return out
        }
        val left = intArrayOf(max)
        val tree = jsonNode("0", root, 0, left)
        val out = JSONObject().put("ok", true).put("package", root.packageName?.toString().orEmpty()).put("windowId", root.windowId)
            .putOpt("obtained", obtained).put("nodes", max - left[0]).put("truncated", left[0] <= 0).put("tree", tree)
        // a tree with nothing usable in it (root only, nothing visible, nothing labelled) says why, like the empty snapshot does
        EmptyTreeReason.of(countFacts(root))?.let { out.put("reason", EmptyTreeReason.reason(it)) }
        return out
    }

    private fun refNode(svc: AppBotA11yService, a: JSONObject, ref: String): Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? {
        val root = resolveRoot(svc, argStr(a, "package"), argInt(a, "windowId"), argInt(a, "displayId")) ?: return null
        val n = nodeAt(root, ref) ?: return null
        return root to n
    }

    private fun staleRef(ref: String) = err("stale_ref", "Ref $ref no longer names a node in that window: read a fresh a11y_snapshot and use its refs.")

    private fun click(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val root = resolveRoot(svc, pkg, win, disp) ?: return err("no_window", "No readable window for that package or windowId.")
        val ref = argStr(a, "ref")
        val hit: AccessibilityNodeInfo
        if (ref != null) {
            hit = nodeAt(root, ref) ?: return staleRef(ref)
        } else {
            val q = argStr(a, "query") ?: return err("invalid_arguments", "Give ref, or query (with optional nth / exact).")
            val list = findMatches(root, q, a.optBoolean("exact", false), 200)
            val nth = (argInt(a, "nth") ?: 0).coerceAtLeast(0)
            hit = list.getOrNull(nth)?.second
                ?: return err("no_match", "No visible node matches \"$q\"" + (if (nth > 0) " at nth=$nth (${list.size} matches)" else "") + ".")
        }
        val was = before(root)
        val pressed = press(svc, root, hit, pkg != null || win != null, pkg)
            ?: return err("click_failed", "The node, its ancestors, its clickable container and a tap at its centre all failed.")
        pressed.refusal?.let { return it }
        return after(svc, pkg, win, disp, was, pressed.how)
    }

    private fun gestureAt(svc: AppBotA11yService, a: JSONObject, long: Boolean): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val ref = argStr(a, "ref")
        val x: Int; val y: Int
        var node: AccessibilityNodeInfo? = null
        var nodeRoot: AccessibilityNodeInfo? = null
        if (ref != null) {
            val (nr, n) = refNode(svc, a, ref) ?: return staleRef(ref)
            nodeRoot = nr
            val r = boundsOf(n)
            if (r.isEmpty) return err("no_bounds", "That node has no on-screen bounds.")
            node = n; x = r.centerX(); y = r.centerY()
        } else {
            x = argInt(a, "x") ?: return err("invalid_arguments", "Give ref, or x and y.")
            y = argInt(a, "y") ?: return err("invalid_arguments", "Give ref, or x and y.")
        }
        val root = nodeRoot ?: resolveRoot(svc, pkg, win, disp)
        var aim: Aim? = null
        if (pkg != null || win != null) {
            aim = aimAt(svc, root ?: return err("no_window", "No readable window for that package or windowId.")) ?: return coveredError()
        }
        if (!(aim?.holds(x, y) ?: inDisplay(svc, x, y))) return err("out_of_display", "($x,$y) is outside the display.")
        val was = before(root)
        val how: String = if (long && node != null && node.isLongClickable && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) "node"
        else {
            if (!gesturesEnabled(svc)) return gesturesDisabledError()
            if (aim != null) gestureRefusal(svc, aim, pkg, x, y)?.let { return it }
            val display = aim?.display ?: 0
            val ok = if (long) runGesture(svc, Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 700, display)
                else tapAt(svc, x.toFloat(), y.toFloat(), display)
            if (!ok) return err("gesture_failed", "The gesture was not performed (is canPerformGestures granted? re-enable the accessibility service after an update).")
            "gesture"
        }
        return after(svc, pkg, win, disp, was, how)
    }

    private fun swipe(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val dur = (argInt(a, "durationMs") ?: 300).coerceIn(50, 3000).toLong()
        val m = svc.resources.displayMetrics
        var x1 = argInt(a, "x1"); var y1 = argInt(a, "y1"); var x2 = argInt(a, "x2"); var y2 = argInt(a, "y2")
        val dir = argStr(a, "direction")?.lowercase()
        var root: AccessibilityNodeInfo? = null
        var refBox: Rect? = null
        val ref = argStr(a, "ref")
        if (dir != null && ref != null) {
            val (nr, n) = refNode(svc, a, ref) ?: return staleRef(ref)
            root = nr
            refBox = boundsOf(n)
        }
        if (root == null) root = resolveRoot(svc, pkg, win, disp)
        // A named call measures on its window's own display, which need not be the phone's.
        var aim: Aim? = null
        if (pkg != null || win != null) {
            aim = aimAt(svc, root ?: return err("no_window", "No readable window for that package or windowId.")) ?: return coveredError()
        }
        if (dir != null) {
            val box: Rect = refBox ?: Rect(0, 0, aim?.width ?: m.widthPixels, aim?.height ?: m.heightPixels)
            if (box.isEmpty) return err("no_bounds", "Nothing to swipe inside.")
            val line = TapTarget.swipeLine(dir, box.left, box.top, box.right, box.bottom)
                ?: return err("invalid_arguments", "direction must be up, down, left or right.")
            x1 = line[0]; y1 = line[1]; x2 = line[2]; y2 = line[3]
        }
        if (x1 == null || y1 == null || x2 == null || y2 == null) return err("invalid_arguments", "Give x1,y1,x2,y2 or a direction.")
        val inside = if (aim != null) aim.holds(x1, y1) && aim.holds(x2, y2) else inDisplay(svc, x1, y1) && inDisplay(svc, x2, y2)
        if (!inside) return err("out_of_display", "The swipe leaves the display.")
        val was = before(root)
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        if (!gesturesEnabled(svc)) return gesturesDisabledError()
        // Android delivers a whole stroke to the window under its first point, so that point decides.
        if (aim != null) gestureRefusal(svc, aim, pkg, x1, y1)?.let { return it }
        if (!runGesture(svc, path, dur, aim?.display ?: 0)) return err("gesture_failed", "The gesture was not performed (is canPerformGestures granted? re-enable the accessibility service after an update).")
        return after(svc, pkg, win, disp, was, "gesture")
    }

    private fun typeInto(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        // Only an explicit "text" (even "") writes; an absent key must never clear the field (NODE-WRITE.md).
        if (!a.has("text")) return err("missing_text", "a11y_type needs a \"text\" argument; send \"text\":\"\" to clear a field on purpose.")
        val text = a.optString("text", "")
        val root = resolveRoot(svc, pkg, win, disp) ?: return err("no_window", "No readable window for that package or windowId.")
        val ref = argStr(a, "ref")
        val node: AccessibilityNodeInfo = if (ref != null) {
            nodeAt(root, ref) ?: return staleRef(ref)
        } else {
            val q = argStr(a, "target")
            var found: AccessibilityNodeInfo? = null
            var second = false
            val exact = a.optBoolean("exact", false)
            walk(root, 2500) { _, n ->
                if (n.isEditable && n.isVisibleToUser && (q == null || matches(n, q, exact))) {
                    if (found == null) found = n else second = true
                }
                !second
            }
            // A named target that matches several inputs is a question, not a guess: ask for the exact node.
            if (q != null && second) return err("ambiguous_target", "More than one visible input matches \"$q\"; nothing was typed. Pass `ref` of the intended input from a11y_snapshot.")
            found ?: return err("no_editable", "No visible editable node" + (if (q != null) " matching \"$q\"" else "") + ".")
        }
        if (!node.isEditable) return err("not_editable", "That node is not an input.")
        val was = before(root)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        var how: String? = null
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) how = "set_text"
        if (how == null) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) how = "focus+set_text"
        }
        if (how == null) {
            val ime = AppBotImeService.instance
            if (ime != null) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val out = ime.typeText(text, false)
                if (!out.contains("\"ok\":false")) how = "ime"
            }
        }
        val done: String = how ?: return err("type_failed", "ACTION_SET_TEXT, focus then SET_TEXT, and the AppBot keyboard all failed.")
        return after(svc, pkg, win, disp, was, done)
    }

    /** The input a clipboard or selection verb acts on: the ref, else the focused input, else the first visible editable. */
    private fun inputNode(root: AccessibilityNodeInfo, a: JSONObject): Pair<AccessibilityNodeInfo?, JSONObject?> {
        val ref = argStr(a, "ref")
        val node: AccessibilityNodeInfo = if (ref != null) {
            nodeAt(root, ref) ?: return null to staleRef(ref)
        } else {
            var found: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            if (found == null) walk(root, 2500) { _, n -> if (found == null && n.isEditable && n.isVisibleToUser) found = n; found == null }
            found ?: return null to err("no_editable", "No focused or visible editable node.")
        }
        if (!node.isEditable) return null to err("not_editable", "That node is not an input.")
        return node to null
    }

    private fun selectText(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val root = resolveRoot(svc, pkg, win, disp) ?: return err("no_window", "No readable window for that package or windowId.")
        val (node, error) = inputNode(root, a)
        if (node == null) return error!!
        val len = node.text?.length ?: 0
        val start: Int; val end: Int
        if (a.optBoolean("all", false)) { start = 0; end = len }
        else {
            start = argInt(a, "start") ?: return err("invalid_arguments", "Give all=true, or start and end.")
            end = argInt(a, "end") ?: return err("invalid_arguments", "Give all=true, or start and end.")
            if (start < 0 || end < start || end > len) return err("out_of_range", "start..end must lie inside 0..$len.")
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)) return err("select_failed", "The input refused ACTION_SET_SELECTION.")
        node.refresh()
        // Offsets only: the answer never carries the text, so a copied or cut string cannot leak through a screen diff.
        settle(quietMs = 150, capMs = 800)
        return JSONObject().put("ok", true).put("performed", "select").put("selection", JSONArray(listOf(node.textSelectionStart, node.textSelectionEnd))).put("length", len)
    }

    private fun clipboardAction(svc: AppBotA11yService, a: JSONObject, action: Int, how: String): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val root = resolveRoot(svc, pkg, win, disp) ?: return err("no_window", "No readable window for that package or windowId.")
        val (node, error) = inputNode(root, a)
        if (node == null) return error!!
        if (action != AccessibilityNodeInfo.ACTION_PASTE && node.textSelectionStart == node.textSelectionEnd)
            return err("no_selection", "Nothing is selected: call a11y_select first.")
        val before = node.text?.toString().orEmpty()
        val selStart = node.textSelectionStart; val selEnd = node.textSelectionEnd
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        // Whatever Android does with the action is what is reported: ok, or the node's own refusal (copy_failed, ...).
        if (!node.performAction(action)) return err("${how}_failed", "Android refused ACTION_${how.uppercase()} on this node.")
        settle(quietMs = 150, capMs = 800)
        node.refresh()
        val res = JSONObject().put("ok", true).put("performed", how).put("lengthBefore", before.length).put("lengthAfter", node.text?.length ?: 0)
        // Copy and cut say what they took: the node's own text at the selection offsets (the text a11y_snapshot shows).
        // Android 10+ stops a background service from reading the clipboard itself, so this is read from the node, not the clipboard.
        if (action != AccessibilityNodeInfo.ACTION_PASTE && selStart in 0..selEnd && selEnd <= before.length)
            res.put("copiedText", before.substring(selStart, selEnd))
        return res
    }

    private fun scrollNode(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val root = resolveRoot(svc, pkg, win, disp) ?: return err("no_window", "No readable window for that package or windowId.")
        val ref = argStr(a, "ref")
        val node: AccessibilityNodeInfo = if (ref != null) nodeAt(root, ref) ?: return staleRef(ref) else firstScrollable(root)
            ?: return err("no_scrollable", "No scrollable node in that window.")
        val forward = a.optBoolean("forward", true)
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val was = before(root)
        if (!node.performAction(action)) return err("scroll_failed", "The container did not scroll (already at the end?).")
        val out = after(svc, pkg, win, disp, was, "scroll")
        // Refs are tree positions, so a scroll renumbers rows: return the whole fresh tree so every ref in the
        // answer is usable at once, and say how far the list moved so a caller can tell a page from a jump.
        val now = resolveRoot(svc, pkg, win, disp)?.let { snapshotLines(it, 400) } ?: return out
        out.put("lines", JSONArray(now.lines.take(120)))
        if (now.lines.size > 120 || now.truncated) out.put("truncated", true)
        out.put("refsFresh", true)
        if (was != null) scrollDelta(was.lines, now.lines)?.let { out.put("movedPx", it) }
        return out
    }

    /** Median vertical shift of rows seen before and after (positive = content moved up); null when none overlap. */
    private fun scrollDelta(before: List<String>, after: List<String>): Int? {
        fun top(line: String) = line.substringAfterLast(" [").split(',').getOrNull(1)?.trim()?.toIntOrNull()
        val was = before.groupBy { SnapshotDiff.sig(it) }.filterValues { it.size == 1 }.mapValues { top(it.value[0]) }
        val shifts = after.groupBy { SnapshotDiff.sig(it) }.filterValues { it.size == 1 }.mapNotNull { (k, v) ->
            val a = was[k]; val b = top(v[0]); if (a != null && b != null && a != b) a - b else null
        }.sorted()
        return if (shifts.isEmpty()) null else shifts[shifts.size / 2]
    }

    private fun history(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val maxPages = (argInt(a, "maxPages") ?: 8).coerceIn(1, 30)
        val merge = HistoryReader.Merge()
        var pages = 0; var stop = "max_pages"
        while (pages < maxPages) {
            val root = resolveRoot(svc, pkg, win, disp) ?: return if (pages == 0)
                err("no_window", "No readable window for that package or windowId: the app is not on screen; use split screen or display 1.") else
                historyResult(merge, pages, "window_gone")
            val page = HistoryReader.page(snapshotLines(root, 400).lines)
            pages++
            val fresh = merge.add(page)
            if (pages == 1 && page.isEmpty()) return historyResult(merge, pages, "no_text_nodes")
            if (pages > 1 && fresh == 0) { stop = "no_new_messages"; break }
            val node = firstScrollable(root) ?: run { stop = "no_scrollable"; null } ?: break
            if (!node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) { stop = "scroll_failed"; break }
            settle()
        }
        return historyResult(merge, pages, stop)
    }

    private fun historyResult(m: HistoryReader.Merge, pages: Int, stop: String) = JSONObject().put("ok", m.messages.isNotEmpty() || stop != "no_text_nodes")
        .put("via", "a11y").put("VIA", "a11y").put("pages", pages).put("stop", stop)
        .also { if (stop == "no_text_nodes") it.put("reason", "no_text_nodes: the window exposes no text or description nodes (needs the OCR rung)") }
        .put("messages", JSONArray(m.messages.map { it.text }))

    private fun firstScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        walk(root, 2500) { _, n -> if (hit == null && n.isScrollable && n.isVisibleToUser) hit = n; hit == null }
        return hit
    }

    private fun waitFor(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val q = argStr(a, "text") ?: return err("invalid_arguments", "Give text.")
        val gone = a.optBoolean("gone", false)
        val timeout = (argInt(a, "timeoutMs") ?: 5000).coerceIn(100, 20000).toLong()
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val t0 = SystemClock.uptimeMillis()
        while (true) {
            val root = resolveRoot(svc, pkg, win, disp)
            val present = root != null && findMatches(root, q, false, 1).isNotEmpty()
            if (present != gone) {
                return JSONObject().put("ok", true).put("found", true).put("gone", gone).put("waitedMs", SystemClock.uptimeMillis() - t0)
            }
            if (SystemClock.uptimeMillis() - t0 >= timeout) {
                return JSONObject().put("ok", false).put("found", false).put("gone", gone).put("waitedMs", SystemClock.uptimeMillis() - t0)
                    .put("error", "timeout").put("message", "\"$q\" ${if (gone) "did not disappear" else "did not appear"} within ${timeout} ms.")
            }
            Thread.sleep(150)
        }
    }

    private fun scrollTo(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val q = argStr(a, "text") ?: return err("invalid_arguments", "Give text.")
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val max = (argInt(a, "maxScrolls") ?: 12).coerceIn(1, 30)
        var scrolls = 0; var endRetries = 0
        while (true) {
            val root = resolveRoot(svc, pkg, win, disp) ?: return err("no_window", "No readable window for that package or windowId.")
            val hit = findMatches(root, q, false, 1).firstOrNull()
            if (hit != null) {
                return JSONObject().put("ok", true).put("found", true).put("ref", hit.first).put("scrolls", scrolls)
                    .put("line", compactLine(hit.first, hit.second) ?: JSONObject.NULL)
            }
            if (scrolls >= max) return JSONObject().put("ok", false).put("found", false).put("scrolls", scrolls)
                .put("error", "not_found").put("message", "\"$q\" was not visible after $scrolls scrolls.")
            val cref = argStr(a, "container")
            val moved = if (cref != null) (nodeAt(root, cref) ?: return staleRef(cref)).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            else {
                // A window can hold several scrollable nodes (a toolbar scroller, then the list): try each, outermost first.
                val all = ArrayList<AccessibilityNodeInfo>()
                walk(root, 2500) { _, n -> if (n.isScrollable && n.isVisibleToUser) all.add(n); true }
                if (all.isEmpty()) return err("no_scrollable", "No scrollable node in that window.")
                all.any { it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
            }
            if (!moved) {
                // The list may still be loading or settling after the last scroll: look again twice before calling it the end.
                if (endRetries < 2) { endRetries++; settle(quietMs = 300, capMs = 1200); Thread.sleep(300); continue }
                return JSONObject().put("ok", false).put("found", false).put("scrolls", scrolls)
                    .put("error", "end_of_list").put("message", "Reached the end of the container without finding \"$q\".")
            }
            scrolls++
            settle(quietMs = 200, capMs = 1200)
        }
    }

    private fun imeAction(svc: AppBotA11yService, a: JSONObject): JSONObject {
        if (Build.VERSION.SDK_INT < 30) return err("unsupported", "ACTION_IME_ENTER needs Android 11.")
        val pkg = argStr(a, "package"); val win = argInt(a, "windowId"); val disp = argInt(a, "displayId")
        val root = resolveRoot(svc, pkg, win, disp)
        val focus = svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return err("no_focused_input", "No input has focus: tap or a11y_type into one first.")
        val was = before(root)
        if (!focus.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
            return err("ime_action_failed", "The focused input did not accept ACTION_IME_ENTER.")
        }
        return after(svc, pkg, win, disp, was, "ime_enter")
    }

    // ---- screenshot ------------------------------------------------------------------------------------------------

    private fun toolResult(text: String, isError: Boolean, image: ByteArray? = null): JSONObject {
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        if (image != null) {
            content.put(JSONObject().put("type", "image").put("data", android.util.Base64.encodeToString(image, android.util.Base64.NO_WRAP))
                .put("mimeType", "image/png"))
        }
        return JSONObject().put("content", content).put("isError", isError)
    }

    /** What a screen capture is aimed at: a display, optionally cropped to one window; [error] is set when the arguments name nothing capturable. */
    internal class CaptureTarget(val display: Int, val crop: Rect?, val error: JSONObject?)

    /** Resolves the displayId/windowId arguments of a screen capture (a11y_screenshot, a11y_ocr) the same way for both. */
    internal fun captureTarget(svc: AppBotA11yService, a: JSONObject): CaptureTarget {
        var display = argInt(a, "displayId") ?: android.view.Display.DEFAULT_DISPLAY
        var crop: Rect? = null
        val winId = argInt(a, "windowId")
        if (winId != null) {
            val w = svc.allWindows().firstOrNull { it.id == winId } ?: return CaptureTarget(display, null, err("no_window", "No window with that windowId."))
            display = svc.displayOf(w)
            crop = Rect().also { w.getBoundsInScreen(it) }
            if (crop.isEmpty) return CaptureTarget(display, null, err("no_window", "That window has no visible area."))
        } else if (display != android.view.Display.DEFAULT_DISPLAY && svc.windowsOfDisplay(display).isEmpty()) {
            return CaptureTarget(display, null, err("no_display", "No display $display with windows this service can see."))
        }
        return CaptureTarget(display, crop, null)
    }

    /** The whole MCP tool result for a11y_screenshot: a text part with the size and an image part (PNG, long edge <= maxEdge). */
    fun screenshotResult(a: JSONObject): JSONObject {
        fun fail(code: String, msg: String) = toolResult(err(code, msg).toString(), true)
        if (Build.VERSION.SDK_INT < 30) {
            return fail("unsupported", "a11y_screenshot needs Android 11 (API 30) or newer; this device runs API ${Build.VERSION.SDK_INT}.")
        }
        val svc = needService() ?: return fail("accessibility_unavailable", "The AppBot accessibility service is not running.")
        val maxEdge = (argInt(a, "maxEdge") ?: 1280).coerceIn(64, 1280)
        val mode = WindowCapturePolicy.mode(a.opt("windowOnly"))
        if (mode != WindowCapturePolicy.Mode.DISPLAY) {
            return try { shootWindow(svc, maxEdge, argInt(a, "windowId"), mode) } catch (e: Exception) { fail("internal_error", e.javaClass.simpleName + ": " + (e.message ?: "")) }
        }
        val target = captureTarget(svc, a)
        if (target.error != null) return toolResult(target.error.toString(), true)
        return try { shoot(svc, maxEdge, target.display, target.crop) } catch (e: Exception) { fail("internal_error", e.javaClass.simpleName + ": " + (e.message ?: "")) }
    }

    /** One captured screen (or window crop) as a software bitmap, or why there is none. [full] is the whole capture's width and height, [cropUsed] the crop in it (all 0 = none). */
    internal class Capture(val bitmap: Bitmap?, val failure: Int, val timedOut: Boolean, val full: IntArray, val cropUsed: IntArray)

    @android.annotation.TargetApi(30)
    internal fun capture(svc: AppBotA11yService, displayId: Int, crop: Rect?): Capture {
        val latch = CountDownLatch(1)
        val shot = arrayOfNulls<Bitmap>(1)
        val full = IntArray(2)
        val cropUsed = IntArray(4) // l,t,r,b of the crop (all 0 = none)
        val failure = intArrayOf(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            svc.takeScreenshot(displayId, executor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    try {
                        val hb = result.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                        val whole = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        if (whole != null) { full[0] = whole.width; full[1] = whole.height }
                        val soft = if (whole != null && crop != null) {
                            val l = crop.left.coerceIn(0, whole.width - 1); val t = crop.top.coerceIn(0, whole.height - 1)
                            val r = crop.right.coerceIn(l + 1, whole.width); val b = crop.bottom.coerceIn(t + 1, whole.height)
                            cropUsed[0] = l; cropUsed[1] = t; cropUsed[2] = r; cropUsed[3] = b
                            Bitmap.createBitmap(whole, l, t, r - l, b - t).also { if (it !== whole) whole.recycle() }
                        } else whole
                        hw?.recycle()
                        hb.close()
                        if (soft != null) shot[0] = soft else failure[0] = -1
                    } catch (_: Exception) { failure[0] = -1 }
                    latch.countDown()
                }
                override fun onFailure(errorCode: Int) { failure[0] = errorCode; latch.countDown() }
            })
            if (!latch.await(6, TimeUnit.SECONDS)) return Capture(null, 0, true, full, cropUsed)
        } finally {
            executor.shutdown()
        }
        return Capture(shot[0], failure[0], false, full, cropUsed)
    }

    /** The error object for a capture that produced no bitmap (timeout, missing capability, secure window, ...). */
    internal fun captureFailure(c: Capture): JSONObject {
        if (c.timedOut) return err("timeout", "Android did not return a screenshot within 6 s.")
        val why = when (c.failure) {
            2 -> "no_screenshot_access" to "The accessibility service has no screenshot capability: re-enable the AppBot accessibility service after updating the APK."
            3 -> "too_frequent" to "Android allows one screenshot about every 333 ms: retry shortly."
            5, 6 -> "secure_window" to "The window blocks screenshots (secure content)."
            else -> "screenshot_failed" to "Android refused the screenshot (code ${c.failure})."
        }
        return err(why.first, why.second)
    }

    @android.annotation.TargetApi(30)
    private fun shoot(svc: AppBotA11yService, maxEdge: Int, displayId: Int, crop: Rect?): JSONObject {
        val cap = capture(svc, displayId, crop)
        val soft = cap.bitmap ?: return toolResult(captureFailure(cap).toString(), true)
        val res = JSONObject().put("ok", true).put("displayId", displayId).put("displayPx", JSONArray(listOf(cap.full[0], cap.full[1])))
        if (crop != null) res.put("crop", JSONArray(cap.cropUsed.toList()))
        return image(soft, maxEdge, res)
    }

    /** windowOnly: that window's own pixels or a refusal, never the display crop. */
    private fun shootWindow(svc: AppBotA11yService, maxEdge: Int, windowId: Int?, mode: WindowCapturePolicy.Mode): JSONObject {
        val cap = WindowCapture.capture(svc, windowId, mode)
        val soft = cap.bitmap ?: return toolResult(err(cap.refusal?.code ?: "screenshot_failed", cap.refusal?.message ?: "No image.").toString(), true)
        return image(soft, maxEdge, JSONObject().put("ok", true).put("windowOnly", true).put("windowId", windowId)
            .put("package", cap.packageName).put("displayId", cap.displayId))
    }

    /** Scales [soft] to [maxEdge], adds the PNG's size to [res] and returns both as the tool result; recycles [soft]. */
    internal fun image(soft: Bitmap, maxEdge: Int, res: JSONObject): JSONObject {
        val longEdge = maxOf(soft.width, soft.height)
        val scale = if (longEdge > maxEdge) maxEdge.toFloat() / longEdge else 1f
        val nw = maxOf(1, (soft.width * scale).toInt()); val nh = maxOf(1, (soft.height * scale).toInt())
        val out = if (nw != soft.width || nh != soft.height) Bitmap.createScaledBitmap(soft, nw, nh, true) else soft
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val bytes = bos.toByteArray()
        val width = out.width; val height = out.height
        if (out !== soft) out.recycle()
        soft.recycle()
        res.put("width", width).put("height", height).put("bytes", bytes.size)
        return toolResult(res.toString(), false, bytes)
    }

    // ---- covered apps ----------------------------------------------------------------------------------------------

    /** Keeps this application window's lines for when it is covered. A password or secret field keeps no text at all. */
    internal fun remember(svc: AppBotA11yService, root: AccessibilityNodeInfo) {
        val pkg = root.packageName?.toString() ?: return
        if (pkg == svc.packageName) return
        val window = svc.allWindows().firstOrNull { it.id == root.windowId } ?: return
        if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return
        val lines = ArrayList<String>()
        val truncated = walk(root, 2500) { ref, n ->
            compactLine(ref, n)?.let { line ->
                // the ref is dropped: a stale ref must not look usable
                lines.add(if (secretNode(n)) "${role(n)} (secret field, content not kept)" else line.substringAfter(' '))
            }
            lines.size < CoveredTreeStore.MAX_LINES
        }
        CoveredTrees.store.put(pkg, svc.displayOf(window), lines, truncated)
    }

    // ---- dispatch --------------------------------------------------------------------------------------------------

    private fun hasAny(a: JSONObject, vararg keys: String) = keys.any { a.has(it) }

    /** The tool's JSON answer as text, or null when this object does not handle the call (the core answers it). */
    @Suppress("UNUSED_PARAMETER")
    fun call(ctx: android.content.Context, name: String, a: JSONObject): String? {
        val handled = name in NAMES || when (name) {
            "a11y_tree" -> hasAny(a, "package", "windowId", "displayId", "compact")
            "a11y_find" -> hasAny(a, "package", "windowId", "displayId", "exact", "nth")
            "a11y_click" -> hasAny(a, "ref", "nth", "exact", "package", "windowId", "displayId")
            "a11y_type" -> true // an undirected call types into the unique match of the active window (several matches: asks for a ref); the exact-identity write is routed before this
            "a11y_scroll" -> true // every scroll answers with fresh refs and the distance moved, not a bare boolean
            else -> false
        }
        if (!handled) return null
        val svc = needService() ?: return err("accessibility_unavailable", "The AppBot accessibility service is not running.").toString()
        return try {
            val askedPkg = argStr(a, "package")
            val askedWin = argInt(a, "windowId")
            if (askedPkg != null && askedWin != null) {
                val actual = svc.allWindows().firstOrNull { it.id == askedWin }?.root?.packageName?.toString()
                if (TapTarget.packagesDisagree(askedPkg, actual)) return err(TapTarget.MISMATCH, TapTarget.MISMATCH_MESSAGE).toString()
            }
            when (name) {
                "a11y_snapshot" -> snapshot(svc, a, true)
                "a11y_inspect" -> A11yInspect.run(svc, a)
                "a11y_ocr" -> A11yOcr.run(svc, a)
                "a11y_select" -> selectText(svc, a)
                "a11y_copy" -> clipboardAction(svc, a, AccessibilityNodeInfo.ACTION_COPY, "copy")
                "a11y_cut" -> clipboardAction(svc, a, AccessibilityNodeInfo.ACTION_CUT, "cut")
                "a11y_paste" -> clipboardAction(svc, a, AccessibilityNodeInfo.ACTION_PASTE, "paste")
                "a11y_tree" -> snapshot(svc, a, a.optBoolean("compact", false))
                "a11y_find" -> find(svc, a)
                "a11y_click" -> click(svc, a)
                "a11y_type" -> typeInto(svc, a)
                "a11y_scroll" -> scrollNode(svc, a)
                "a11y_tap" -> gestureAt(svc, a, false)
                "a11y_long_press" -> gestureAt(svc, a, true)
                "a11y_swipe" -> swipe(svc, a)
                "a11y_wait" -> waitFor(svc, a)
                "a11y_history" -> history(svc, a)
                "a11y_scroll_to" -> scrollTo(svc, a)
                "ime_action" -> imeAction(svc, a)
                else -> return null
            }.toString()
        } catch (e: Exception) {
            err("internal_error", e.javaClass.simpleName + ": " + (e.message ?: "")).toString()
        }
    }

    private fun find(svc: AppBotA11yService, a: JSONObject): JSONObject {
        val pkg = argStr(a, "package")
        val win = argInt(a, "windowId")
        val display = argInt(a, "displayId")
        val q = argStr(a, "query") ?: return err("invalid_arguments", "Give a non-empty query (text, desc or id).")
        val exact = a.optBoolean("exact", false)
        val primary = resolveRoot(svc, pkg, win, display)
        val result = if (exact && pkg != null && win == null) {
            val exposed = (if (display == null) svc.allWindows() else svc.windowsOfDisplay(display))
                .asSequence()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root }
            ExactVisibleWindowSearch.find(primary, exposed, pkg,
                { it.packageName?.toString() }, { it.windowId }) { root ->
                findMatches(root, q, exact = true, limit = 50, confineToRoot = true)
            }
        } else {
            primary?.let { ExactVisibleWindowSearch.Result(it, findMatches(it, q, exact, 50, confineToRoot = exact)) }
        } ?: return err("no_window", "No readable window for that package or windowId.")
        val (root, list) = result
        val arr = JSONArray()
        for ((ref, n) in list) {
            arr.put(JSONObject().put("ref", ref).put("line", compactLine(ref, n) ?: JSONObject.NULL))
        }
        return JSONObject().put("ok", true).put("package", root.packageName?.toString().orEmpty()).put("windowId", root.windowId)
            .put("count", arr.length()).put("matches", arr)
    }
}

/** Which nodes the compact tree keeps. Compose reports desc-only tabs as not "visible to user", so a labelled node
 * whose bounds lie inside its own window still counts (item 14: ChatGPT's 채팅/Dot/둘러보기 tabs vanished from compact:true). */
object CompactKeep {
    fun keep(visible: Boolean, labelled: Boolean, actionableOrPassword: Boolean, node: IntArray, window: IntArray): Boolean {
        if (!labelled && !actionableOrPassword) return false
        if (visible) return true
        val nonEmpty = node[2] > node[0] && node[3] > node[1]
        val inside = window[2] > window[0] && window[3] > window[1] &&
            node[0] < window[2] && node[2] > window[0] && node[1] < window[3] && node[3] > window[1]
        return labelled && nonEmpty && inside
    }
}
