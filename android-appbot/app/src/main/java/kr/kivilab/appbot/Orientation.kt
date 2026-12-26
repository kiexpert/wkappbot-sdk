package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `where` tool: what is on this phone and how to use it, in one read-only call. The dispatcher answers it from
 * [McpBackend.phoneFacts] and the same rules as the on-load briefing. Pure Kotlin (no Android types).
 */
internal object Orientation {
    const val NAME = "where"

    private const val DESCRIPTION = "Start here: what is on this phone (model, Android, AppBot version, open apps, whether it can " +
        "read the screen) and how to work it. No screen text, no actions."

    private val NEXT = listOf(
        "Once per session: wkappbot_cli args \"skill read on-load\".",
        "Before any action: wkappbot_cli args \"skill search <three or more words of what the phone owner asked>\".",
        "Look: a11y_windows (open windows), then a11y_tree or a11y_find (controls by name). app_list lists the apps.",
        "All command verbs: wkappbot_cli args \"help\".",
    )

    fun addTool(tools: JSONArray): JSONArray {
        if ((0 until tools.length()).any { tools.optJSONObject(it)?.optString("name") == NAME }) return tools
        return tools.put(JSONObject().put("name", NAME).put("description", DESCRIPTION)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", false)))
    }

    fun answer(phone: JSONObject): JSONObject = JSONObject().put("ok", true).put("phone", phone)
        .put("rules", McpActionGate.RULES).put("next", JSONArray(NEXT))
}
