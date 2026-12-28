package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** MCP face of [BrowserController]: the owner's in-app browser. Independent of the a11y service. */
object BrowserTools {
    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("browser_open", "Open an http(s) URL in the owner's in-app browser (offscreen Chromium WebView, persistent logins). Returns status, title, hasTextarea.", JSONObject()
            .put("url", str("http(s) URL"))),
        Triple("browser_eval", "Run JavaScript in the in-app browser page; returns the JSON-encoded result", JSONObject()
            .put("js", str("JavaScript expression or IIFE"))),
        Triple("browser_screenshot", "Base64 PNG of the in-app browser page; refused while a password, one-time code or card field is on it", JSONObject()),
        Triple("browser_snapshot", "Snapshot of the in-app browser page: numbered refs (e1, e2, ...) for the visible links, buttons and fields; password, one-time code and card values are hidden. Pass delta true for only the entries added, changed or removed since the last snapshot.", JSONObject()
            .put("delta", JSONObject().put("type", "boolean").put("description", "Return only what changed since the previous snapshot of this page"))),
        Triple("browser_act", "Act on an element of the in-app browser page by a ref from browser_snapshot: op click, type, press, scroll, or expect (wait until a text appears or is gone, or the url matches).", JSONObject()
            .put("op", str("click, type, press, scroll or expect"))
            .put("ref", str("Ref from browser_snapshot, for click, type, press and scroll"))
            .put("text", str("Text to enter, for type"))
            .put("key", str("Key name, for press (for example Enter)"))
            .put("dy", JSONObject().put("type", "integer").put("description", "Pixels to scroll, for scroll"))
            .put("kind", str("For expect: text, text_gone or url"))
            .put("value", str("For expect: the text or the url fragment to look for"))
            .put("timeoutMs", JSONObject().put("type", "integer").put("description", "For expect: how long to wait, at most 10000"))),
        Triple("browser_type", "Type text into the element matching a CSS selector", JSONObject()
            .put("selector", str("CSS selector")).put("text", str("Text to enter"))),
        Triple("browser_click", "Click the element matching a CSS selector", JSONObject()
            .put("selector", str("CSS selector"))),
        Triple("browser_need_human", "Bring the browser to the foreground so the owner can do a login, captcha or SMS-code step himself", JSONObject()
            .put("reason", str("What the owner needs to do"))
            .put("touchToTakeover", JSONObject().put("type", "boolean")
                .put("description", "Show the page first; pause automation on the first direct touch"))),
    )

    val NAMES: Set<String> = TOOLS.map { it.first }.toSet()
    /** Reads never count as destructive: a screenshot and a snapshot change nothing on the page. */
    val DESTRUCTIVE: Set<String> = NAMES - setOf("browser_screenshot", "browser_snapshot")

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

    internal fun snapshotExpression(snapshotJs: String, a: JSONObject): String {
        require(!a.has("delta") || a.opt("delta") is Boolean) { "delta must be true or false" }
        return wrapped("window.__wkSnapOpts", JSONObject().put("delta", a.optBoolean("delta", false)), snapshotJs)
    }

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

    internal fun actExpression(actJs: String, options: JSONObject): String = wrapped("window.__wkOp", options, actJs)

    fun call(ctx: Context, name: String, a: JSONObject, controlReturn: ((Int) -> Unit)? = null): String? {
        if (name !in NAMES) return null
        return try {
            val b = BrowserController
            val data: Any = when (name) {
                "browser_open" -> b.open(ctx, a.optString("url"), controlReturn)
                "browser_eval" -> b.eval(ctx, a.optString("js"))
                "browser_screenshot" -> b.guardedScreenshot(ctx)
                "browser_snapshot" -> b.eval(ctx, snapshotExpression(script(ctx, "snapshot.js"), a))
                "browser_act" -> b.eval(ctx, actExpression(script(ctx, "act.js"), actOptions(a)))
                "browser_type" -> b.type(ctx, a.optString("selector"), a.optString("text"))
                "browser_click" -> b.click(ctx, a.optString("selector"))
                else -> b.needHuman(ctx, a.optString("reason", "login / captcha / SMS code"), a.optBoolean("touchToTakeover", false))
            }
            JSONObject().put("ok", true).put("result", data).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName).toString()
        }
    }

    /** `browser open|eval|screenshot|type|click|human ...` -> the same tools via wkappbot_cli. */
    fun cli(ctx: Context, argv: List<String>, controlReturn: ((Int) -> Unit)? = null): String {
        val v = argv.getOrNull(1)?.lowercase().orEmpty()
        val a = JSONObject()
        val tool = when (v) {
            "open" -> "browser_open".also { a.put("url", argv.getOrNull(2).orEmpty()) }
            "eval" -> "browser_eval".also { a.put("js", argv.drop(2).joinToString(" ")) }
            "screenshot" -> "browser_screenshot"
            "type" -> "browser_type".also { a.put("selector", argv.getOrNull(2).orEmpty()).put("text", argv.drop(3).joinToString(" ")) }
            "click" -> "browser_click".also { a.put("selector", argv.getOrNull(2).orEmpty()) }
            "show" -> "browser_need_human".also { a.put("touchToTakeover", true).put("reason", "직접 조작") }
            "human" -> "browser_need_human".also { a.put("reason", argv.drop(2).joinToString(" ").ifEmpty { "login / captcha / SMS code" }) }
            else -> return "{\"ok\":false,\"error\":\"usage: browser open <url>|eval <js>|screenshot|type <selector> <text>|click <selector>|human <reason>\"}"
        }
        return call(ctx, tool, a, controlReturn)!!
    }
}
