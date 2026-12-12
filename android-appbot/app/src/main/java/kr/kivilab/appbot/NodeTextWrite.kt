package kr.kivilab.appbot

import org.json.JSONObject

/** The same fail-closed write contract is used by the MCP tool, CLI and signed core host. */
internal data class NodeTextWrite(val text: String, val target: String, val packageName: String, val windowId: Int) {
    companion object {
        const val USAGE = "Provide text, exact target (resource ID or content description), packageName and windowId from a fresh accessibility inspection, or pass `ref` from a11y_snapshot."
        const val CLI_USAGE = "usage: a11y type <text> <exact-target> <package-name> <window-id>"

        fun parse(args: JSONObject): NodeTextWrite? {
            val text = args.opt("text") as? String ?: return null
            val target = (args.opt("target") as? String)?.takeIf { it.isNotBlank() } ?: return null
            val packageName = (args.opt("packageName") as? String)?.takeIf { it.isNotBlank() } ?: return null
            val window = args.opt("windowId") as? Number ?: return null
            val doubleWindow = window.toDouble()
            val id = doubleWindow.toInt()
            if (id < 0 || id.toDouble() != doubleWindow) return null
            return NodeTextWrite(text, target, packageName, id)
        }

        fun cli(argv: List<String>): JSONObject {
            if (argv.size != 6) return JSONObject()
            val windowId = argv[5].toIntOrNull() ?: return JSONObject()
            return JSONObject().put("text", argv[2]).put("target", argv[3])
                .put("packageName", argv[4]).put("windowId", windowId)
        }
    }
}

internal enum class NodeWriteCode(val description: String) {
    VERIFIED("The same node returned the requested value."),
    INVALID_TARGET(NodeTextWrite.USAGE),
    ACCESSIBILITY_DISABLED("Enable WKAppBot in Settings > Accessibility."),
    STALE_WINDOW("The inspected app or window is no longer active. Inspect again."),
    TARGET_NOT_FOUND("No editable node has that exact resource ID or content description."),
    AMBIGUOUS_TARGET("More than one editable node has that exact identity. No write attempted. Pass `ref` of the intended input from a11y_snapshot."),
    INCOMPLETE_TREE("The search was cut short and found no match. No write attempted. Inspect again or pass `ref` from a11y_snapshot."),
    UNSUPPORTED_TARGET("The node is hidden, disabled, sensitive, or does not support direct text writes."),
    STALE_TARGET("The editable node changed before the write. Inspect again."),
    WRITE_REJECTED("Android did not accept the direct write."),
    WRITE_UNVERIFIED("The request may have been applied, but readback did not confirm it. Inspect before retrying.");

    val ok: Boolean get() = this == VERIFIED
    fun json(): String = JSONObject().put("ok", ok).put("code", name).put("message", description).toString()
}

internal fun performNodeTextWrite(service: AppBotA11yService?, args: JSONObject): NodeWriteCode {
    val request = NodeTextWrite.parse(args) ?: return NodeWriteCode.INVALID_TARGET
    return service?.writeNodeText(request) ?: NodeWriteCode.ACCESSIBILITY_DISABLED
}
