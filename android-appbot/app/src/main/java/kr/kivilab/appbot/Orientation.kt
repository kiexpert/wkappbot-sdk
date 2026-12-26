package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `where` tool: what runs on this phone and how to use it, in one read-only call. It answers BEFORE the locks (a lost
 * agent calls it first), so it is orientation only: no screen text, no open apps, no file content, no token, no path.
 * The dispatcher answers it from [McpBackend.phoneFacts] and fixed words. Pure Kotlin (no Android types).
 */
internal object Orientation {
    const val NAME = "where"

    private const val DESCRIPTION = "Start here: what runs on this phone, the tool families, how the locks work and what to " +
        "call next. Answers before any skill is read. No screen text, no files, no actions."

    private val NEXT = listOf(
        "Next call: wkappbot_cli args \"skill read on-load\".",
        "Before any action: wkappbot_cli args \"skill search <three or more words of what the phone owner asked>\".",
        "Then look: a11y_windows (open windows), a11y_tree or a11y_find (controls by name), app_list (apps).",
        "All command verbs: wkappbot_cli args \"help\".",
    )

    private val FAMILIES = mapOf(
        "screen" to "a11y_windows, a11y_tree, a11y_find, a11y_snapshot, a11y_screenshot",
        "actions" to "a11y_click, a11y_type, a11y_scroll, a11y_tap, global_action",
        "apps" to "app_list, app_launch, intent",
        "files" to "saf_grant, saf_list, saf_read, saf_write (only folders the owner granted)",
        "browser" to "browser_open, browser_eval, browser_screenshot",
        "messages" to "ai_list, ai_send, ai_recv, ai_ack",
        "commands" to "wkappbot_cli",
    )

    private const val GATE = "A result starting REFUSED[<name>-lock] means the call did NOT run; its text says the one move that " +
        "opens that lock (usually: read the named skills, or run a skill search), then retry."

    fun addTool(tools: JSONArray): JSONArray {
        if ((0 until tools.length()).any { tools.optJSONObject(it)?.optString("name") == NAME }) return tools
        return tools.put(JSONObject().put("name", NAME).put("description", DESCRIPTION)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", false)))
    }

    fun answer(phone: JSONObject): JSONObject = JSONObject().put("ok", true).put("phone", phone)
        .put("toolFamilies", JSONObject(FAMILIES)).put("gate", GATE)
        .put("rules", McpActionGate.RULES).put("next", JSONArray(NEXT))
}
