package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject

/** MCP face of [BrowserController]: the owner's in-app browser. Independent of the a11y service. */
object BrowserTools {
    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)

    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("browser_open", "Open an http(s) URL in the owner's in-app browser (offscreen Chromium WebView, persistent logins). Returns status, title, hasTextarea.", JSONObject()
            .put("url", str("http(s) URL"))),
        Triple("browser_eval", "Run JavaScript in the in-app browser page; returns the JSON-encoded result", JSONObject()
            .put("js", str("JavaScript expression or IIFE"))),
        Triple("browser_screenshot", "Base64 PNG of the in-app browser page", JSONObject()),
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
    val DESTRUCTIVE: Set<String> = NAMES - "browser_screenshot"

    fun call(ctx: Context, name: String, a: JSONObject, controlReturn: ((Int) -> Unit)? = null): String? {
        if (name !in NAMES) return null
        return try {
            val b = BrowserController
            val data: Any = when (name) {
                "browser_open" -> b.open(ctx, a.optString("url"), controlReturn)
                "browser_eval" -> b.eval(ctx, a.optString("js"))
                "browser_screenshot" -> b.screenshot(ctx)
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
