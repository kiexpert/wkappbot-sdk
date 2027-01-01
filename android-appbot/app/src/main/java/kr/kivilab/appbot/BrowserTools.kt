package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** MCP face of [BrowserController]: the owner's in-app browser. Independent of the a11y service. */
object BrowserTools {
    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
    private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)

    private fun fillFieldSchema(): JSONObject = JSONObject().put("type", "object")
        .put("properties", JSONObject()
            .put("ref", str("Ref from browser_snapshot"))
            .put("value", str("Text to enter, or the option value or label to choose in a dropdown"))
            .put("checked", bool("For a checkbox or radio button: true to check it, false to clear a checkbox"))
            .put("clear", bool("For a text field: replace its text (default true)")))
        .put("required", JSONArray().put("ref"))

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("browser_open", "Open an http(s) URL in the owner's in-app browser (offscreen Chromium WebView, persistent logins). Desktop mode is the default: a desktop Chrome User-Agent (the WebView's own Chrome version) and a wide viewport, so sites serve their PC pages; pass mode \"mobile\" to use the WebView's Android User-Agent for this tab instead (it stays until changed). A public http:// URL is upgraded to https:// (cleartext stays off) and answers upgradedFrom. With slot 2 to 9 it opens or reuses that numbered tab instead (tabId web-<slot>, slot, created, finished, mode; the mode applies to that tab too); slot 1 (default) is the SDK tab, exactly as before. Returns status, title, hasTextarea; a page with no progress for a while answers stuck=true, stillLoading=true and its progress: the load is not stopped, so look again with browser_snapshot (the view is first given a private window for the same load, lent=true; never a second request).", JSONObject()
            .put("url", str("http(s) URL"))
            .put("mode", JSONObject().put("type", "string").put("enum", JSONArray().put("desktop").put("mobile"))
                .put("description", "Browser mode for this tab: desktop (default, desktop Chrome User-Agent + wide viewport) or mobile (WebView's own Android User-Agent + default viewport). Omitted: the tab keeps its current mode."))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_eval", "Run JavaScript in the in-app browser page; returns the JSON-encoded result", JSONObject()
            .put("js", str("JavaScript expression or IIFE"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_screenshot", "Base64 PNG of the in-app browser page; refused while a password, one-time code or card field is on it. The answer's source says where the picture came from: frame (the frame the page's private display drew), onscreen (the page is in front, software draw) or fallback (no frame came in time: the software draw, which may paint a scrolled page blank or at the wrong scale)", JSONObject()
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_snapshot", "Snapshot of the in-app browser page: numbered refs (e1, e2, ...) for the visible links, buttons and fields; password, one-time code and card values are hidden. Waits for a page load in flight and for DOM changes to settle first. Pass delta true for only the entries added, changed or removed since the last snapshot (reset true lists the whole page after a navigation).", JSONObject()
            .put("delta", bool("Return only what changed since the previous snapshot of this page"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_find", "Find entries in the in-app browser snapshot by text or regular expression (case-insensitive over role, label and value) without reading the whole snapshot: returns only the matching lines with their refs. Read-only.", JSONObject()
            .put("query", str("Text (or regular expression with regex true) to look for"))
            .put("regex", bool("Treat query as a JavaScript regular expression. It runs in the page without a time limit, so avoid nested repeats such as (a+)+"))
            .put("role", str("Only entries with this role (for example link, button, textbox, checkbox, radio, combobox)"))
            .put("limit", int("Maximum matches to return, 1 to 100 (default 20)"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_act", "Act on an element of the in-app browser page by a ref from browser_snapshot: op click, type, press, scroll, or expect (wait until a text appears or is gone, or the url matches). After click or press it waits for the page to load or settle and reports navigated, url and title. press Enter submits the form of a text field or clicks a button.", JSONObject()
            .put("op", str("click, type, press, scroll or expect"))
            .put("ref", str("Ref from browser_snapshot, for click, type, press and scroll"))
            .put("text", str("Text to enter, for type"))
            .put("key", str("Key name, for press (for example Enter)"))
            .put("dy", int("Pixels to scroll, for scroll"))
            .put("kind", str("For expect: text, text_gone or url"))
            .put("value", str("For expect: the text or the url fragment to look for"))
            .put("timeoutMs", int("For expect: how long to wait, at most 10000"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_fill_form", "Fill several fields in the in-app browser page in one call, by refs from browser_snapshot: text fields, checkboxes (checked), radio buttons (checked true) and dropdowns (value is the option value or label). Returns the fields it filled and one final snapshot.", JSONObject()
            .put("fields", JSONObject().put("type", "array").put("description", "Fields to fill, in order").put("items", fillFieldSchema()))
            .put("delta", bool("Return only what changed in the final snapshot"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_type", "Type text into the element matching a CSS selector", JSONObject()
            .put("selector", str("CSS selector")).put("text", str("Text to enter"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_click", "Click the element matching a CSS selector", JSONObject()
            .put("selector", str("CSS selector"))
            .put("slot", BrowserSlotArgs.schema())),
        Triple("browser_need_human", "Bring the browser to the foreground so the owner can do a login, captcha or SMS-code step himself", JSONObject()
            .put("reason", str("What the owner needs to do"))
            .put("touchToTakeover", bool("Show the page first; pause automation on the first direct touch"))
            .put("slot", BrowserSlotArgs.schema())),
    )

    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()
    /** Reads never count as destructive: a screenshot, a snapshot and a find change nothing on the page. */
    val DESTRUCTIVE: Set<String> = NAMES - setOf("browser_screenshot", "browser_snapshot", "browser_find")

    private val scripts = ConcurrentHashMap<String, String>()

    /** A page script from assets/browser, read once per process. */
    internal fun script(ctx: Context, name: String): String = scripts.getOrPut(name) {
        ctx.assets.open("browser/$name").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /**
     * One expression that sets the script's options and then runs the script, so [BrowserController.eval] answers it the
     * same way it answers browser_eval, promises included. [opts] is built with the JSON library, never by joining strings.
     */
    internal fun wrapped(slot: String, opts: JSONObject, script: String): String =
        "(function(){$slot=$opts;return (\n$script\n);})()"

    /** Runs several expression scripts in order inside one expression; the last one's value is the answer. */
    internal fun combined(vararg blocks: String): String = "(" + blocks.joinToString(",\n") + ")"

    internal fun snapshotOptions(a: JSONObject): JSONObject {
        require(!a.has("delta") || a.opt("delta") is Boolean) { "delta must be true or false" }
        return JSONObject().put("delta", a.optBoolean("delta", false))
    }

    internal fun snapshotExpression(domJs: String, snapshotJs: String, a: JSONObject): String =
        wrapped("window.__wkSnapOpts", snapshotOptions(a), combined(domJs, snapshotJs))

    /** The options act.js reads, validated. Unknown ops and missing fields are refused before anything runs in the page. */
    internal fun actOptions(a: JSONObject): JSONObject {
        val op = a.optString("op")
        return when (op) {
            "expect" -> {
                val kind = a.optString("kind")
                require(kind == "text" || kind == "text_gone" || kind == "url") { "expect needs kind: text, text_gone or url" }
                require(a.opt("value") is String) { "expect needs a string value" }
                JSONObject().put("op", op).put("kind", kind).put("value", a.getString("value")).also {
                    if (a.has("timeoutMs")) it.put("timeoutMs", a.optLong("timeoutMs"))
                }
            }
            "click", "type", "press", "scroll" -> {
                val ref = a.optString("ref")
                require(ref.isNotEmpty()) { "$op needs a ref from browser_snapshot" }
                JSONObject().put("action", op).put("ref", ref).also {
                    when (op) {
                        "type" -> { require(a.opt("text") is String) { "type needs a text string" }; it.put("text", a.getString("text")) }
                        "press" -> { val key = a.optString("key"); require(key.isNotEmpty()) { "press needs a key" }; it.put("key", key) }
                        "scroll" -> it.put("dy", a.optInt("dy", 0))
                    }
                }
            }
            else -> throw IllegalArgumentException(
                "unknown op: ${op.ifEmpty { "(none)" }}; use click, type, press, scroll or expect")
        }
    }

    internal fun findOptions(a: JSONObject): JSONObject {
        val query = a.opt("query") as? String ?: ""
        require(query.isNotEmpty()) { "find needs a non-empty query string" }
        require(!a.has("regex") || a.opt("regex") is Boolean) { "regex must be true or false" }
        require(!a.has("role") || a.opt("role") is String) { "role must be a string" }
        val limit = if (a.has("limit")) {
            val n = a.opt("limit") as? Number ?: throw IllegalArgumentException("limit must be an integer")
            n.toInt().also { require(it in 1..100) { "limit must be from 1 to 100" } }
        } else 20
        return JSONObject().put("query", query).put("regex", a.optBoolean("regex", false)).put("limit", limit).also {
            val role = a.optString("role").trim().lowercase()
            if (role.isNotEmpty()) it.put("role", role)
        }
    }

    internal fun fillOptions(a: JSONObject): JSONObject {
        val arr = a.opt("fields") as? JSONArray ?: throw IllegalArgumentException("fill_form needs a fields array")
        require(arr.length() in 1..50) { "fields must hold 1 to 50 entries" }
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val f = arr.opt(i) as? JSONObject ?: throw IllegalArgumentException("fields[$i] must be an object with a ref")
            val ref = f.opt("ref") as? String ?: ""
            require(ref.isNotEmpty()) { "fields[$i] needs a ref from browser_snapshot" }
            require(!f.has("value") || f.opt("value") is String) { "fields[$i].value must be a string" }
            require(!f.has("checked") || f.opt("checked") is Boolean) { "fields[$i].checked must be true or false" }
            require(!f.has("clear") || f.opt("clear") is Boolean) { "fields[$i].clear must be true or false" }
            require(f.has("value") || f.has("checked")) { "fields[$i] needs a value or checked" }
            val o = JSONObject().put("ref", ref)
            if (f.has("value")) o.put("value", f.getString("value"))
            if (f.has("checked")) o.put("checked", f.getBoolean("checked"))
            if (f.has("clear")) o.put("clear", f.getBoolean("clear"))
            out.put(o)
        }
        return JSONObject().put("fields", out)
    }

    internal fun actExpression(actJs: String, options: JSONObject): String = wrapped("window.__wkOp", options, actJs)

    /** Waits for DOM mutations to stop (settle.js): a short quiet window, capped at maxMs. Returns null when it cannot run. */
    private fun settle(ctx: Context, quietMs: Int, minMs: Int, maxMs: Int, slot: Int = 1): String? = runCatching {
        val opts = JSONObject().put("quietMs", quietMs).put("minMs", minMs).put("maxMs", maxMs)
        BrowserController.eval(ctx, wrapped("window.__wkSettle", opts, script(ctx, "settle.js")), slot)
    }.getOrNull()

    /**
     * Where the page stands after an action. A navigation may begin only while the page settles (a script that waits
     * before it moves on), so the answer is taken after the settling, and a load that began meanwhile is waited for.
     */
    private fun landed(ctx: Context, seq: Int, graceMs: Long, minMs: Int, maxMs: Int, slot: Int = 1): JSONObject {
        BrowserController.afterAction(ctx, slot, seqBefore = seq, graceMs = graceMs)
        settle(ctx, quietMs = 150, minMs = minMs, maxMs = maxMs, slot = slot)
        return BrowserController.afterAction(ctx, slot, seqBefore = seq, graceMs = 0)
    }

    private fun snapshot(ctx: Context, a: JSONObject, slot: Int = 1): String {
        val opts = snapshotOptions(a)
        BrowserController.waitIdle(ctx, slot)
        settle(ctx, quietMs = 120, minMs = 0, maxMs = 500, slot = slot)
        return BrowserController.eval(ctx, wrapped("window.__wkSnapOpts", opts,
            combined(script(ctx, "dom.js"), script(ctx, "snapshot.js"))), slot)
    }

    private fun find(ctx: Context, a: JSONObject, slot: Int = 1): String {
        val opts = findOptions(a)
        BrowserController.waitIdle(ctx, slot)
        settle(ctx, quietMs = 100, minMs = 0, maxMs = 400, slot = slot)
        return BrowserController.eval(ctx, wrapped("window.__wkFindOpts", opts,
            combined(script(ctx, "dom.js"), script(ctx, "find.js"))), slot)
    }

    private fun act(ctx: Context, a: JSONObject, slot: Int = 1): String {
        val opts = actOptions(a)
        if (opts.optString("op") == "expect") return BrowserController.eval(ctx, actExpression(script(ctx, "act.js"), opts), slot)
        val seq = BrowserController.navSeq(ctx, slot)
        val raw = BrowserController.eval(ctx, actExpression(script(ctx, "act.js"), opts), slot)
        val out = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
        if (!out.optBoolean("ok", false)) return out.toString()
        val op = opts.optString("action")
        val nav = landed(ctx, seq, if (op == "click" || op == "press") 300L else 100L, minMs = 80, maxMs = 1200, slot = slot)
        out.put("navigated", nav.optBoolean("navigated"))
        if (nav.has("url")) out.put("url", nav.optString("url"))
        if (nav.has("title")) out.put("title", nav.optString("title"))
        if (nav.has("error") && nav.optBoolean("navigated")) out.put("navigationError", nav.optString("error"))
        return out.toString()
    }

    private fun fillForm(ctx: Context, a: JSONObject, slot: Int = 1): String {
        val opts = fillOptions(a)
        val delta = snapshotOptions(a).optBoolean("delta", false)
        val seq = BrowserController.navSeq(ctx, slot)
        val raw = BrowserController.eval(ctx, wrapped("window.__wkFillOpts", opts,
            combined(script(ctx, "dom.js"), script(ctx, "fill.js"))), slot)
        val out = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
        if (!out.optBoolean("ok", false)) return out.toString()
        val nav = landed(ctx, seq, 300L, minMs = 100, maxMs = 1500, slot = slot)
        out.put("navigated", nav.optBoolean("navigated"))
        if (nav.has("url")) out.put("url", nav.optString("url"))
        if (nav.has("title")) out.put("title", nav.optString("title"))
        runCatching {
            val snap = BrowserController.eval(ctx, snapshotExpression(script(ctx, "dom.js"), script(ctx, "snapshot.js"),
                JSONObject().put("delta", delta)), slot)
            out.put("snapshot", JSONObject(snap))
        }.onFailure { out.put("snapshotError", it.message ?: "snapshot failed") }
        return out.toString()
    }

    /** browser_open's optional mode: null when absent (the tab keeps its mode); refused when not desktop or mobile. */
    internal fun openMode(a: JSONObject): BrowserMode? {
        if (!a.has("mode")) return null
        val mode = BrowserMode.parse(a.opt("mode") as? String)
        require(mode != null) { "mode must be desktop or mobile" }
        return mode
    }

    /**
     * A call that named slot 2..9 runs on that numbered tab only: the same tool bodies as slot 1 with that slot's
     * WebView as the target. browser_open is the one tool that may open the tab and carries the same mode option;
     * every other tool is refused with [BrowserSlotArgs.NOT_OPEN] when the slot has no live page. Nothing here
     * falls back to slot 1.
     */
    private fun slotted(ctx: Context, name: String, a: JSONObject, slot: Int, controlReturn: ((Int) -> Unit)?): Any {
        val b = BrowserController
        if (name == "browser_open") return b.openSlot(ctx, a.optString("url"), slot, controlReturn, openMode(a))
        BrowserSlotArgs.requireOpen(slot) { b.slotOpen(it) }
        return when (name) {
            "browser_eval" -> b.eval(ctx, a.optString("js"), slot)
            "browser_screenshot" -> b.guardedScreenshot(ctx, slot)
            "browser_snapshot" -> snapshot(ctx, a, slot)
            "browser_find" -> find(ctx, a, slot)
            "browser_act" -> act(ctx, a, slot)
            "browser_fill_form" -> fillForm(ctx, a, slot)
            "browser_type" -> b.type(ctx, a.optString("selector"), a.optString("text"), slot)
            "browser_click" -> b.click(ctx, a.optString("selector"), slot)
            else -> b.needHuman(ctx, a.optString("reason", "login / captcha / SMS code"), a.optBoolean("touchToTakeover", false), slot)
        }
    }

    fun call(ctx: Context, name: String, a: JSONObject, controlReturn: ((Int) -> Unit)? = null): String? {
        if (name !in NAMES) return null
        return try {
            val b = BrowserController
            val slot = BrowserSlotArgs.target(a, creates = name == "browser_open") { b.slotOpen(it) }
            val data: Any = if (slot == BrowserSlotArgs.DEFAULT) when (name) {
                "browser_open" -> b.open(ctx, a.optString("url"), controlReturn, openMode(a))
                "browser_eval" -> b.eval(ctx, a.optString("js"))
                "browser_screenshot" -> b.guardedScreenshot(ctx)
                "browser_snapshot" -> snapshot(ctx, a)
                "browser_find" -> find(ctx, a)
                "browser_act" -> act(ctx, a)
                "browser_fill_form" -> fillForm(ctx, a)
                "browser_type" -> b.type(ctx, a.optString("selector"), a.optString("text"))
                "browser_click" -> b.click(ctx, a.optString("selector"))
                else -> b.needHuman(ctx, a.optString("reason", "login / captcha / SMS code"), a.optBoolean("touchToTakeover", false))
            } else slotted(ctx, name, a, slot, controlReturn)
            // Any browser_* call on this slot is activity for its home card: the tab moves to the top of the feed.
            b.markSlotUsed(slot)
            val out = JSONObject().put("ok", true).put("result", data)
            // The picture's source: frame (the private display's own frame), onscreen, or fallback (no frame in
            // time: the software draw, which can paint a scrolled page blank). Never hide a fallback behind ok.
            if (name == "browser_screenshot") out.put("source", b.lastShotSource)
            return out.toString()
        } catch (e: Exception) {
            val error = e.message ?: e.javaClass.simpleName
            JSONObject().put("ok", false).put("error", error).also {
                if (error.startsWith(BrowserSlotArgs.NOT_OPEN)) it.put("code", BrowserSlotArgs.NOT_OPEN)
            }.toString()
        }
    }

    /** `browser open|eval|screenshot|type|click|human ...` -> the same tools via wkappbot_cli. */
    fun cli(ctx: Context, argv: List<String>, controlReturn: ((Int) -> Unit)? = null): String {
        val v = argv.getOrNull(1)?.lowercase().orEmpty()
        val a = JSONObject()
        val tool = when (v) {
            "open" -> "browser_open".also { a.put("url", argv.getOrNull(2).orEmpty()); argv.getOrNull(3)?.let { m -> a.put("mode", m) } }
            "eval" -> "browser_eval".also { a.put("js", argv.drop(2).joinToString(" ")) }
            "screenshot" -> "browser_screenshot"
            "type" -> "browser_type".also { a.put("selector", argv.getOrNull(2).orEmpty()).put("text", argv.drop(3).joinToString(" ")) }
            "click" -> "browser_click".also { a.put("selector", argv.getOrNull(2).orEmpty()) }
            "show" -> "browser_need_human".also { a.put("touchToTakeover", true).put("reason", "직접 조작") }
            "human" -> "browser_need_human".also { a.put("reason", argv.drop(2).joinToString(" ").ifEmpty { "login / captcha / SMS code" }) }
            else -> return "{\"ok\":false,\"error\":\"usage: browser open <url> [desktop|mobile]|eval <js>|screenshot|type <selector> <text>|click <selector>|human <reason>\"}"
        }
        return call(ctx, tool, a, controlReturn)!!
    }
}
