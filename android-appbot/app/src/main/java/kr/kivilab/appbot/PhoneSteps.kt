package kr.kivilab.appbot

import org.json.JSONObject

/** A phone command line as the accessibility tool call that carries it out. */
internal object PhoneSteps {
    /** `--no-enter` is what a desktop flow writes on typing; the phone never presses Enter. */
    val FLAGS = setOf("--launch", "--no-enter")

    fun call(argv: List<String>): Pair<String, JSONObject>? {
        val words = argv.filter { it !in FLAGS }
        if (!FlowSteps.cliTargeted(words)) return null
        val (pkg, name) = FlowSteps.target(words[2])!!
        val args = JSONObject().put("package", pkg)
        return when (words[1]) {
            "click" -> if (words.size != 3) null else "a11y_click" to args.put("query", name).put("exact", true)
            "type" -> if (words.size != 4) null else "a11y_type" to args.put("target", name).put("exact", true).put("text", words[3])
            else -> if (words.size != 3) null else "a11y_scroll_to" to args.put("text", name)
        }
    }
}
