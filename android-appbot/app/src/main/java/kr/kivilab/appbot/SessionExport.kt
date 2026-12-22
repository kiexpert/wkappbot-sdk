package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * session_export: the SDK half of getting hookless transcripts out of the phone. Rows are written as recorded and masked at
 * push time (kih wk_hist_mask), so a puller pages them with session_read and uses this manifest to prove completeness: per-file counts of rows,
 * tool_use, tool_result and unmatched calls, whether an init row exists, and session ids that appear under two client folders.
 */
object SessionExport {
    class Counts(var rows: Int = 0, var toolUse: Int = 0, var toolResult: Int = 0, var unmatched: Int = 0,
                 var hasInit: Boolean = false, var sessionId: String? = null, var claudeSessionId: String? = null)

    /** Count one session file's JSONL text. Unmatched = tool_use with no tool_result plus tool_result with no tool_use. */
    fun count(text: String): Counts {
        val c = Counts(); val uses = HashSet<String>(); val results = HashSet<String>()
        text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val row = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
            c.rows++
            if (c.sessionId == null) c.sessionId = row.optString("sessionId").ifEmpty { null }
            if (c.claudeSessionId == null) c.claudeSessionId = row.optJSONObject("appbotClient")?.optString("claudeSessionId")?.ifEmpty { null }
            if (row.optString("subtype") == "init") c.hasInit = true
            val blocks = row.optJSONObject("message")?.optJSONArray("content") ?: return@forEach
            for (i in 0 until blocks.length()) {
                val b = blocks.optJSONObject(i) ?: continue
                when (b.optString("type")) {
                    "tool_use" -> { c.toolUse++; uses.add(b.optString("id")) }
                    "tool_result" -> { c.toolResult++; results.add(b.optString("tool_use_id")) }
                }
            }
        }
        c.unmatched = uses.count { it !in results } + results.count { it !in uses }
        return c
    }

    fun manifest(root: File, callerKey: String?): JSONObject {
        val files = JSONArray(); val byId = HashMap<String, MutableSet<String>>()
        var rows = 0; var use = 0; var res = 0; var unmatched = 0
        root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { d ->
            d.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") && SessionTools.ownedBy(it, callerKey) }?.sortedBy { it.name }?.forEach { f ->
                val c = count(f.readText())
                c.sessionId?.let { byId.getOrPut(it) { sortedSetOf() }.add(d.name) }
                rows += c.rows; use += c.toolUse; res += c.toolResult; unmatched += c.unmatched
                files.put(JSONObject().put("client", d.name).put("file", f.name).put("bytes", f.length()).put("rows", c.rows)
                    .put("tool_use", c.toolUse).put("tool_result", c.toolResult).put("unmatched", c.unmatched).put("hasInit", c.hasInit)
                    .put("sessionId", c.sessionId ?: JSONObject.NULL).put("claudeSessionId", c.claudeSessionId ?: JSONObject.NULL))
            }
        }
        val shared = JSONArray(); byId.filter { it.value.size > 1 }.forEach { (id, clients) -> shared.put(JSONObject().put("sessionId", id).put("clients", JSONArray(clients.toList()))) }
        return JSONObject().put("ok", true).put("files", files).put("sharedSessionIds", shared)
            .put("totals", JSONObject().put("files", files.length()).put("rows", rows).put("tool_use", use).put("tool_result", res).put("unmatched", unmatched))
    }
}
