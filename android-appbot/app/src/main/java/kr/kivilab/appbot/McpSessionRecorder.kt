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
    /** The skill reads and searches of each AI app, kept in and answered from the same files. */
    internal fun receipts(sessions: McpSessionIds, seal: (String) -> String?, isSector: (String) -> Boolean) = SkillReceiptLog(sessions, clients, log, seal, isSector)

    /** The client of a record kept under this session number before clients were saved with the number. */
    fun earlierClient(owner: String, sessionId: String): String? = runCatching { log().soleClientOf(owner, sessionId) }.getOrNull()

    class Rec(val request: () -> Unit, val reply: (JSONObject?) -> Unit, val verdict: HarnessVerdict = HarnessVerdict("allow"))

    companion object {
        /** Dictation state can carry what was said (dictation_status, `dictation status`): it never enters a transcript. */
        fun dictationRedacted(name: String, args: JSONObject, result: JSONObject): JSONObject =
            if (name != "dictation_status" &&
                !(name == "wkappbot_cli" && McpArgs.argvOf(args.opt("args")).firstOrNull().equals("dictation", ignoreCase = true))) result
            else JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "[dictation status: not recorded]")))
                .put("isError", result.optBoolean("isError"))
    }

    /** Secrets just taken out of a request: no later row may carry them. */
    fun hide(secrets: List<String>) { if (secrets.isNotEmpty()) runCatching { log().hide(secrets) } }

    /** [record] is the request as it may be written; [req] is what the judge reads. */
    fun begin(req: JSONObject, token: String, uid: Int?, pkg: String?, header: String?, record: JSONObject = req, client: String? = null): Rec? {
        val method = req.optString("method")
        if (method != "initialize" && method != "tools/call") return null
        val params = req.optJSONObject("params") ?: JSONObject()
        val ci = (if (method == "initialize") params.optJSONObject("clientInfo") else null)
            ?: clients.clientInfoForSession(header)
        // a Claude client may pass its own session id (initialize clientInfo._meta / params._meta) and the tool_use id of the call (params._meta)
        val meta = params.optJSONObject("_meta")
        val claudeSid = (meta?.optString("claudeSessionId") ?: ci?.optJSONObject("_meta")?.optString("claudeSessionId"))?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: clients.claudeSessionForSession(header)
        if (method == "initialize") {
            if (header != null) clients.rememberSessionClient(header, params.optJSONObject("clientInfo"), claudeSid)
        } else if (header != null && claudeSid != null) {
            // A Claude client may send its own session id only on tool calls: keep it for this session number too.
            clients.rememberSessionClient(header, null, claudeSid)
        }
        val caller = Caller(ci?.optString("name")?.ifEmpty { null }, ci?.optString("version")?.ifEmpty { null }, pkg, uid, claudeSid, SessionLog.ownerKey(token), client)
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
                    val kept = record.optJSONObject("params")?.optJSONObject("arguments") ?: JSONObject()
                    if (unlogged(name)) Rec({}, {}, v)
                    else Rec({
                        runCatching { transcript.recordToolUse(caller, sid, id, name, kept, claudeToolUseId) }
                        if (v.verdict != "allow") runCatching { transcript.recordVerdict(caller, sid, id, v.verdict, v.text, v.skill, v.source, v.coreVersion) }
                    }, { r -> r?.optJSONObject("result")?.let { res0 ->
                        // a one-time code never enters a transcript
                        val res = if (name == "code_wait") JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "[code_wait result: code redacted]")))
                            .put("isError", res0.optBoolean("isError")) else AgentCliNotices.redactResult(dictationRedacted(name, args, res0))
                        runCatching { transcript.recordToolResult(caller, sid, id, res) } } }, v)
                }
            }
        }
    }
}
