package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Host-owned seam for the core's `wkappbot cdp <verb>` on Android: the verbs resolve to the built-in WebView browser
 * (a slot of [BrowserController]) instead of a Chrome debugging socket. It never opens a network port.
 *
 * Reach: only a `data:text/html` page (opaque origin), so a verb can never run script inside a logged-in site.
 * A "port" is virtual: [PORT_BASE] + slot, a handle for tools that address a page as `cdp:<port>`.
 */
internal object CdpAdapter {
    const val PORT_BASE = 9220
    const val USAGE = "usage: cdp ports | cdp eval <js> | cdp click <selector> | cdp type <selector> <text> | cdp screenshot  [--tab 1..9 | --port 9221..9229] | cdp close --tab 2..9"

    sealed class Parsed {
        object Ports : Parsed()
        data class Eval(val js: String, val slot: Int) : Parsed()
        data class Click(val selector: String, val slot: Int) : Parsed()
        data class Type(val selector: String, val text: String, val slot: Int) : Parsed()
        data class Shot(val slot: Int) : Parsed()
        data class Close(val slot: Int) : Parsed()
    }

    val VERBS = setOf("ports", "eval", "click", "type", "screenshot", "close")

    fun isDataPage(url: String?): Boolean = url != null && url.startsWith("data:text/html", ignoreCase = true)

    fun slotOfPort(port: Int): Int? = (port - PORT_BASE).takeIf { it in 1..9 }

    /** `cdp <verb> ...` (typed argv). Null when it is not a well-formed seam command. */
    fun parse(argv: List<String>): Parsed? {
        if (argv.firstOrNull() != "cdp") return null
        val verb = argv.getOrNull(1) ?: return null
        if (verb !in VERBS) return null
        var rest = argv.drop(2)
        var slot = 1
        val n = rest.size
        if (n >= 2 && (rest[n - 2] == "--tab" || rest[n - 2] == "--port")) {
            val v = rest[n - 1].toIntOrNull() ?: return null
            slot = (if (rest[n - 2] == "--tab") v.takeIf { it in 1..9 } else slotOfPort(v)) ?: return null
            rest = rest.dropLast(2)
        }
        return when (verb) {
            "ports" -> Parsed.Ports.takeIf { rest.isEmpty() && slot == 1 }
            "screenshot" -> Parsed.Shot(slot).takeIf { rest.isEmpty() }
            "close" -> Parsed.Close(slot).takeIf { rest.isEmpty() }
            "eval" -> rest.joinToString(" ").takeIf { it.isNotBlank() }?.let { Parsed.Eval(it, slot) }
            "click" -> rest.singleOrNull()?.takeIf { it.isNotBlank() }?.let { Parsed.Click(it, slot) }
            "type" -> if (rest.size >= 2 && rest[0].isNotBlank()) Parsed.Type(rest[0], rest.drop(1).joinToString(" "), slot) else null
            else -> null
        }
    }

    fun ports(pages: List<Pair<Int, String?>>): JSONObject {
        val arr = JSONArray()
        pages.sortedBy { it.first }.forEach { (slot, url) ->
            arr.put(JSONObject().put("port", PORT_BASE + slot).put("slot", slot)
                .put("tabId", if (slot == 1) "sdk" else "web-$slot")
                .put("dataPage", isDataPage(url)))
        }
        return JSONObject().put("ok", true).put("network", false).put("ports", arr)
            .put("note", "virtual cdp:<port> handles for in-app WebView slots; no debugging socket is opened; verbs reach data:text/html pages only")
    }

    /** Runs a parsed verb; the caller has already passed the harness gate. */
    fun run(ctx: Context, p: Parsed): JSONObject = try {
        when (p) {
            Parsed.Ports -> ports(BrowserController.slotPages(ctx))
            is Parsed.Eval -> JSONObject().put("ok", true).put("slot", p.slot).put("result", org.json.JSONTokener(BrowserController.eval(ctx, p.js, p.slot, true)).nextValue())
            is Parsed.Click -> JSONObject().put("ok", true).put("slot", p.slot).put("result", org.json.JSONTokener(BrowserController.click(ctx, p.selector, p.slot, true)).nextValue())
            is Parsed.Type -> JSONObject().put("ok", true).put("slot", p.slot).put("result", org.json.JSONTokener(BrowserController.type(ctx, p.selector, p.text, p.slot, true)).nextValue())
            is Parsed.Close -> {
                BrowserController.agentClose(p.slot)
                JSONObject().put("ok", true).put("slot", p.slot).put("closed", true)
            }
            is Parsed.Shot -> {
                val png = BrowserController.screenshot(ctx, p.slot, true)
                JSONObject().put("ok", true).put("slot", p.slot).put("pngBase64", png)
                    .put("source", BrowserController.lastShotSource)
            }
        }
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
    }
}
