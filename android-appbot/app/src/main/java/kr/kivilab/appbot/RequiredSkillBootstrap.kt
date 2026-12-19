package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Android-side bootstrap response adapter. Not installed in McpServer: the production manifest
 * and on-device content provider must be established before enabling it. A caller cannot turn
 * this on or manufacture the existing authentication result via a tool argument.
 */
internal class RequiredSkillBootstrap(
    private val gate: RequiredSkillOnLoad,
    private val provider: LocalCatalog,
    private val enabled: Boolean = false,
) {
    /** Trusted in-process catalog that interprets only bootstrap queries. */
    interface LocalCatalog {
        /** Returns complete, non-budgeted text for this ID, or null if unavailable. */
        fun fullText(id: String): String?
        fun search(query: List<String>): String?
    }

    /** Parsed/validated Android call, never a caller assertion of authenticated identity. */
    data class ToolCall(
        val name: String,
        val argv: List<String> = emptyList(),
        val usesOutputFilter: Boolean = false,
    )

    /**
     * Run at the authenticated phone's MCP tools/call entry point, before dispatching an ordinary
     * tool. [sendComplete] must deliver this exact untrimmed MCP result on the same call; return
     * true only after its write succeeded, false for any replaced, partial, or failed write.
     * Protocol traffic is handled by the existing authenticated MCP route, not by this adapter.
     *
     * True means intercepted (ordinary dispatch must not run); false leaves ordinary dispatch to
     * the caller's existing authorization and policy checks.
     */
    fun dispatch(
        session: RequiredSkillOnLoad.VerifiedSession?,
        tool: ToolCall,
        sendComplete: (JSONObject) -> Boolean,
    ): Boolean {
        if (!enabled) return false
        val request = classify(tool)
        when (val decision = gate.admit(session, request)) {
            is RequiredSkillOnLoad.Decision.Block -> sendComplete(block(decision))
            is RequiredSkillOnLoad.Decision.BootstrapRead -> {
                val id = (request as RequiredSkillOnLoad.Call.FullSkillRead).id
                val full = try { provider.fullText(id)?.takeIf { it.isNotBlank() } } catch (_: Exception) { null }
                var outcome = RequiredSkillOnLoad.ReadOutcome.FAILURE
                try {
                    if (full == null) {
                        sendComplete(failure("Required skill is unavailable."))
                    } else if (sendComplete(message(full, false))) {
                        outcome = RequiredSkillOnLoad.ReadOutcome.FULL_SUCCESS
                    }
                } finally {
                    gate.recordDelivery(decision.ticket, outcome)
                }
            }
            RequiredSkillOnLoad.Decision.Allow -> {
                if (request != RequiredSkillOnLoad.Call.SkillSearch) return false
                val result = try { provider.search(tool.argv.drop(2)) } catch (_: Exception) { null }
                sendComplete(if (result == null) failure("Skill search is unavailable.") else message(result, false))
            }
        }
        return true
    }

    private fun classify(tool: ToolCall): RequiredSkillOnLoad.Call {
        if (tool.name != "wkappbot_cli" || tool.usesOutputFilter || tool.argv.firstOrNull() != "skill") {
            return RequiredSkillOnLoad.Call.Ordinary
        }
        return when (tool.argv.getOrNull(1)) {
            "read" -> if (tool.argv.size == 3) RequiredSkillOnLoad.Call.FullSkillRead(tool.argv[2]) else RequiredSkillOnLoad.Call.Ordinary
            "search" -> if (tool.argv.size > 2 && tool.argv.drop(2).all { it.isNotBlank() && !it.startsWith("-") }) {
                RequiredSkillOnLoad.Call.SkillSearch
            } else RequiredSkillOnLoad.Call.Ordinary
            else -> RequiredSkillOnLoad.Call.Ordinary
        }
    }

    private fun message(text: String, isError: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", isError)

    private fun failure(text: String): JSONObject = message(text, true)
        .put("structuredContent", JSONObject().put("ok", false)
            .put("error", "on_load_skill_unavailable").put("phase", "pre_execution"))

    private fun block(decision: RequiredSkillOnLoad.Decision.Block): JSONObject {
        val reason = when (decision.reason) {
            RequiredSkillOnLoad.Reason.CONFIG_REQUIRED -> "manifest_unavailable"
            RequiredSkillOnLoad.Reason.VERIFIED_SESSION_REQUIRED -> "verified_session_required"
            RequiredSkillOnLoad.Reason.REQUIRED_SKILLS_NOT_READ -> "required_skills_not_read"
        }
        return message("AppBot on-load is incomplete; the ordinary tool did not run.", true)
            .put("structuredContent", JSONObject().put("ok", false)
                .put("error", "on_load_blocked").put("phase", "pre_execution")
                .put("reason", reason).put("missing", JSONArray(decision.missing)))
    }
}
