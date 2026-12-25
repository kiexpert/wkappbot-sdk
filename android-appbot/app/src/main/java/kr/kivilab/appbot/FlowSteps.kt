package kr.kivilab.appbot

import org.json.JSONObject

/** Turns a successful tool call into the command line that does it again. No node refs, no coordinates. */
internal object FlowSteps {
    /** Tool calls that change the screen and can be asked about their target before they run. */
    val TARGETED = setOf("a11y_click", "a11y_type", "a11y_scroll_to")
    private val UNREPLAYABLE = setOf("a11y_tap", "a11y_long_press", "a11y_swipe", "a11y_scroll", "global_action", "ime_type", "ime_key")

    /** `phone:<package>#<name>` as `a11y click|type|scroll-to` take it; null when [word] is not one. */
    fun target(word: String): Pair<String, String>? =
        word.takeIf { it.startsWith("phone:") && '#' in it }?.removePrefix("phone:")?.split('#', limit = 2)
            ?.takeIf { it[0].isNotBlank() && it[1].isNotBlank() }?.let { it[0] to it[1] }

    fun cliTargeted(argv: List<String>) = argv.size >= 3 && argv[0] == "a11y" && argv[1] in setOf("click", "type", "scroll-to") &&
        target(argv[2]) != null

    /** null: the call does not change the screen, so it is no step. [described] is what [TARGETED] calls aimed at. */
    fun of(tool: String, args: JSONObject, argv: List<String>, described: JSONObject?): FlowBook.Done? {
        fun aimed(verb: String, text: String?): FlowBook.Done {
            val pkg = described?.optString("package").orEmpty()
            val name = described?.optString("name").orEmpty()
            if (pkg.isEmpty() || name.isEmpty()) return FlowBook.Done(null, why = described?.optString("why")?.ifEmpty { null }
                ?: "its target has no name to find it by again")
            val words = listOf("a11y", verb, "phone:$pkg#$name") + listOfNotNull(text)
            return FlowBook.Done(words, secret = described!!.optBoolean("password"))
        }
        return when {
            tool == "a11y_click" -> aimed("click", null)
            tool == "a11y_type" -> aimed("type", args.optString("text"))
            tool == "a11y_scroll_to" -> aimed("scroll-to", null)
            tool == "app_launch" -> args.optString("packageName").ifEmpty { null }?.let { FlowBook.Done(listOf("app", "launch", it)) }
                ?: FlowBook.Done(null, why = "launch the app by packageName to record it")
            tool == "browser_open" -> FlowBook.Done(listOf("browser", "open", args.optString("url")))
            tool == "browser_click" -> FlowBook.Done(listOf("browser", "click", args.optString("selector")))
            tool == "browser_type" -> FlowBook.Done(listOf("browser", "type", args.optString("selector"), args.optString("text")))
            tool in UNREPLAYABLE -> FlowBook.Done(null, why = "$tool aims by position, which does not survive another screen")
            tool != "wkappbot_cli" || argv.size < 3 -> null
            cliTargeted(argv) -> FlowBook.Done(argv, secret = described?.optBoolean("password") == true)
            argv[0] == "app" && argv[1] == "launch" -> FlowBook.Done(argv)
            argv[0] == "browser" && argv[1] in setOf("open", "click", "type") -> FlowBook.Done(argv)
            else -> null
        }
    }
}
