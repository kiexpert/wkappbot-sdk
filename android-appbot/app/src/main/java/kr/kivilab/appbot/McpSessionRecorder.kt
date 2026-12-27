package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Records the conversation that passes through the MCP server (initialize, tool_use, verdict, tool_result) into the session log and asks the harness
 * judge first. No Android types: the phone and the JVM host run this same class; only the judge, the log and the "own tool" test are injected.
 */
class McpSessionRecorder(
    private val clients: ClientRegistry,
    private val log: () -> SessionLog,
    private val judge: (tool: String, args: JSONObject, caller: Caller, recent: List<JSONObject>) -> HarnessVerdict,
    /** Tools whose own calls are not written to the log (reading the log is not logged into the log). */
    private val unlogged: (String) -> Boolean,
) {
    class Rec(val request: () -> Unit, val reply: (JSONObject?) -> Unit, val verdict: HarnessVerdict = HarnessVerdict("allow"))

    private fun fromCoveredCache(result: JSONObject): Boolean {
        val content = result.optJSONArray("content") ?: return false
        return (0 until content.length()).any { content.optJSONObject(it)?.optString("text")?.contains("\"obtained\":\"cached\"") == true }
    }

    fun begin(req: JSONObject, token: String, uid: Int?, pkg: String?, header: String?): Rec? {
        val method = req.optString("method")
        if (method != "initialize" && method != "tools/call") return null
        val params = req.optJSONObject("params") ?: JSONObject()
        val ci = (if (method == "initialize") params.optJSONObject("clientInfo") else null)
            ?: clients.clientInfoForSession(header) ?: clients.clientInfoFor(token)
        // a Claude client may pass its own session id (initialize clientInfo._meta / params._meta) and the tool_use id of the call (params._meta)
        val meta = params.optJSONObject("_meta")
        val claudeSid = (meta?.optString("claudeSessionId") ?: ci?.optJSONObject("_meta")?.optString("claudeSessionId"))?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: clients.claudeSessionForSession(header) ?: clients.claudeSessionFor(token)
        if (method == "initialize") {
            if (claudeSid != null) clients.rememberClaudeSession(token, claudeSid)
            if (header != null) clients.rememberSessionClient(header, params.optJSONObject("clientInfo"), claudeSid)
        }
        val caller = Caller(ci?.optString("name")?.ifEmpty { null }, ci?.optString("version")?.ifEmpty { null }, pkg, uid, claudeSid, SessionLog.ownerKey(token))
        val claudeToolUseId = meta?.optString("claudeToolUseId")?.takeIf { it.isNotEmpty() } ?: meta?.optString("claudecode/toolUseId")?.takeIf { it.isNotEmpty() }
        val sid = header?.takeIf { it.isNotBlank() } ?: SessionLog.derivedSessionId(token, caller.name)
        val transcript = log()
        val id = req.opt("id")?.toString()
        return when (method) {
            "initialize" -> Rec({ runCatching { transcript.recordInit(caller, sid, params.optString("protocolVersion"), params.optJSONObject("clientInfo")) } }, {})
            else -> {
                val name = params.optString("name")
                if (id == null) null
                else {
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    // 1. JUDGE FIRST: the guard never depends on the recorder working
                    val v = judge(name, args, caller, runCatching { transcript.recent(caller, sid) }.getOrDefault(emptyList()))
                    if (unlogged(name)) Rec({}, {}, v)
                    else Rec({
                        runCatching { transcript.recordToolUse(caller, sid, id, name, args, claudeToolUseId) }
                        if (v.verdict != "allow") runCatching { transcript.recordVerdict(caller, sid, id, v.verdict, v.text, v.skill, v.source, v.coreVersion) }
                    }, { r -> r?.optJSONObject("result")?.let { res0 ->
                        // a one-time code never enters a transcript
                        // a one-time code never enters a transcript, and neither does text kept from a covered app
                        val hidden = if (name == "code_wait") "[code_wait result: code redacted]"
                            else if (fromCoveredCache(res0)) "[cached tree of a covered app: not logged]" else null
                        val res = if (hidden != null) JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", hidden)))
                            .put("isError", res0.optBoolean("isError")) else AgentCliNotices.redactResult(res0)
                        runCatching { transcript.recordToolResult(caller, sid, id, res) } } }, v)
                }
            }
        }
    }
}
