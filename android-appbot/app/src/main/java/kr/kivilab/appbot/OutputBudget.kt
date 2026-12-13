package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The output stage for read tools (owner order): every read tool result passes through the AppBot core's `core.budget` (OTA, services/wksig/src/budget-core.js)
 * so what a remote AI reads is bounded and marked: `budget` (bytes, default 6000) is what the kept content may use, `keep` is a list of terms that survive.
 * Without a usable core a Kotlin fallback only truncates and marks the cut. JSON results stay valid JSON in the core; the fallback truncates plain text.
 * File pages are lossless; an explicitly requested preview does not return a pagination cursor.
 */
object OutputBudget {
    const val DEFAULT = 6000

    /**
     * A screen structure dump (a11y_tree) is cut by position in the core, so at 6000 bytes a nested Compose screen collapsed to its first-child
     * chain of empty Panes with zeroed bounds (measured on the emulator, APK 716). dumpTree is already bounded by its own node budget; this default
     * holds a whole screen (about 16 KB measured). An explicit budget still wins.
     */
    const val TREE_DEFAULT = 48_000
    const val MIN = 200
    const val MAX = 4_000_000
    const val MARKER_ALLOWANCE = 240

    /** Read tools whose output is bounded here. a11y_inspect has its own budget/keep; session_read/pull page by their own maxBytes; writes and launches are small. */
    val TOOLS: Set<String> = setOf(
        "a11y_tree", "a11y_find", "a11y_snapshot", "a11y_windows", "a11y_window_tree", "a11y_window_screenshot",
        "saf_read", "saf_list", "kakao_rooms", "kakao_read", "kakao_files", "browser_eval", "app_list", "wkappbot_cli",
    )

    class Request(val budget: Int, val keep: List<String>, val filePreview: Boolean = false)

    /** Removes `budget` and `keep` from [args] (the tool must not see them) and returns what the caller asked for; null when the tool is not budgeted. */
    fun take(tool: String, args: JSONObject): Request? {
        if (tool !in TOOLS) return null
        val given = (args.opt("budget") as? Number)?.toInt()
        val keepRaw = args.opt("keep")
        args.remove("budget"); args.remove("keep")
        val keep = when (keepRaw) {
            is String -> keepRaw.split(';', ',').map { it.trim() }
            is JSONArray -> (0 until keepRaw.length()).mapNotNull { keepRaw.optString(it).takeIf { s -> s.isNotBlank() } }
            else -> emptyList()
        }.filter { it.isNotEmpty() }.take(32)
        // Window and app inventory is a machine contract (ids, flags, structure): it is cut only when the caller asks for a budget or keep terms.
        if (isInventory(tool, args) && given == null && keep.isEmpty()) return null
        // A byte cursor is only valid for an intact page. Preserve the old exact-read contract,
        // including offset-only reads whose length is supplied by SafStore's default.
        val filePreview = tool == "saf_read"
        if (filePreview && (args.has("offset") || args.has("length") || (given == null && keep.isEmpty()))) return null
        return Request((given ?: if (isTree(tool, args)) TREE_DEFAULT else DEFAULT).coerceIn(MIN, MAX), keep, filePreview)
    }

    private fun isInventory(tool: String, args: JSONObject): Boolean {
        // app_list is an inventory too: a position cut dropped the packageName of later apps, and app_launch needs that id.
        if (tool == "a11y_windows" || tool == "a11y_window_tree" || tool == "app_list") return true
        return cliA11y(tool, args) in setOf("windows", "window_tree")
    }

    private fun isTree(tool: String, args: JSONObject): Boolean = tool == "a11y_tree" || cliA11y(tool, args) == "tree"

    /** The verb of a `wkappbot_cli` call shaped `a11y <verb> ...`, else null. */
    private fun cliA11y(tool: String, args: JSONObject): String? {
        if (tool != "wkappbot_cli") return null
        val raw = args.opt("args")
        val first = when (raw) {
            is JSONArray -> (0 until minOf(raw.length(), 2)).map { raw.optString(it).lowercase() }
            is String -> raw.trim().lowercase().split(Regex("\\s+")).take(2)
            else -> emptyList()
        }
        return if (first.size == 2 && first[0] == "a11y") first[1] else null
    }

    fun schemaProps(): JSONObject = JSONObject()
        .put("budget", JSONObject().put("type", "integer").put("description", "Output size in bytes the kept content may use (200..4000000, default 6000; 48000 for a11y_tree); the dropped marker is extra"))
        .put("keep", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
            .put("description", "Terms (case-insensitive) whose parts are kept first when the output is cut"))

    /** Adds the budget/keep properties to every budgeted tool in [tools] (a tools/list array). */
    fun extendSchemas(tools: JSONArray) {
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            if (t.optString("name") !in TOOLS) continue
            val schema = t.optJSONObject("inputSchema") ?: JSONObject().also { t.put("inputSchema", it.put("type", "object")) }
            val props = schema.optJSONObject("properties") ?: JSONObject().also { schema.put("properties", it) }
            val extra = schemaProps()
            if (t.optString("name") == "saf_read") {
                extra.getJSONObject("budget").put("description",
                    "Opt-in preview budget in bytes (200..4000000); offset/length always return an exact page. Shortened previews have no nextOffset.")
            }
            for (k in extra.keys()) if (!props.has(k)) props.put(k, extra.get(k))
        }
    }

    /** Applies the budget to every text block of a tool result; error results pass untouched. */
    fun apply(req: Request, result: JSONObject, core: (String) -> String?): JSONObject {
        if (result.optBoolean("isError", false)) return result
        val content = result.optJSONArray("content") ?: return result
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") != "text") continue
            val text = block.optString("text")
            if (utf8Size(text) <= req.budget) continue
            val input = JSONObject().put("text", text).put("budget", req.budget).put("keep", JSONArray(req.keep)).toString()
            val viaCore = runCatching { core(input)?.let { JSONObject(it).getString("text") } }.getOrNull()
            val bounded = viaCore ?: fallback(text, req.budget)
            if (req.filePreview && bounded != text) {
                // Never let clients splice an abbreviated preview into a supposedly exact file.
                val preview = runCatching { JSONObject(bounded) }.getOrNull()
                    ?: JSONObject().put("text", bounded)
                preview.remove("nextOffset")
                block.put("text", preview.put("preview", true).put("truncated", true).toString())
            } else {
                block.put("text", bounded)
            }
        }
        return result
    }

    /** No core: cut at the budget on a code point and say so. */
    fun fallback(text: String, budget: Int): String {
        val sb = StringBuilder(); var n = 0; var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i); val len = Character.charCount(cp)
            val b = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
            if (n + b > budget) break
            sb.appendCodePoint(cp); n += b; i += len
        }
        return sb.toString() + "\n[budget: kept the first $n of ${utf8Size(text)} bytes (no core output stage); pass budget=<bytes> for more]"
    }

    fun utf8Size(s: String): Int {
        var n = 0; var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i); i += Character.charCount(cp)
            n += when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
        }
        return n
    }
}
