package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The lock stage of one MCP tools/call, shared by the phone's McpServer and the plain-JVM host (android-appbot/jvmhost) so CI exercises the SAME code
 * the device runs: the on-load + intent locks, the debug-only gate probe, and the one-time briefing appended to a session's first result.
 * Pure Kotlin (no Android types).
 */
object McpGateStage {
    sealed class Outcome {
        /** Reply with this tool result; the tool does not run. */
        class Answer(val result: JSONObject, val refused: Boolean) : Outcome()
        /** The locks let the call through: run the tool. */
        object Proceed : Outcome()
    }

    fun textResult(text: String, isError: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", isError)

    /**
     * Decides one call. [bypassed] is the debuggable-only stateless-QA bypass; [debuggable] also enables `__gate_probe` (the gate decides, the tool is NOT run).
     * [onRefusal] runs once per refused call (the caller counts it against the live session).
     */
    fun before(gate: McpActionGate, session: String?, name: String, args: JSONObject, bypassed: Boolean, debuggable: Boolean,
               phoneNotices: Boolean = false, caller: String? = null, onRefusal: (JSONObject) -> Unit = {}): Outcome {
        val decision = if (bypassed && debuggable && !gate.listRequired) McpActionGate.Decision.Allow else gate.check(session, name, args, phoneNotices, caller)
        if (decision is McpActionGate.Decision.Refuse) {
            val refused = gate.refusalResult(decision)
            onRefusal(refused)
            return Outcome.Answer(refused, true)
        }
        if (args.optBoolean("__gate_probe", false) && debuggable) return Outcome.Answer(textResult("gate_probe: allowed (tool not run)", false), false)
        return Outcome.Proceed
    }

    /**
     * On-load lock: append the briefing on the first tools/call of this verified session. Appended LAST, so content[0] stays the tool's own result
     * (clients parse content[0].text as JSON). A null session id fails open (no briefing).
     */
    fun appendBriefing(gate: McpActionGate, session: String?, r: JSONObject) {
        if (!gate.markOnloadServed(session)) return
        val content = r.optJSONArray("content") ?: JSONArray().also { r.put("content", it) }
        content.put(JSONObject().put("type", "text").put("text", McpActionGate.BRIEFING))
    }
}
