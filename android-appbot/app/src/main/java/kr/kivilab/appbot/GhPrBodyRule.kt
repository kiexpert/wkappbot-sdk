package kr.kivilab.appbot

import org.json.JSONObject

/**
 * A pull request body holds three lines, each alone on its line: the spec, the app that wrote it and a skill to read.
 * The same text rules as `judge` in .github/scripts/pr-duties.js: keep both app lists equal.
 */
internal object GhPrBodyRule {
    private val APPS = listOf("Claude Code", "Codex", "ChatGPT", "Dot", "Pickle", "Antigravity", "Gemini", "OpenCode",
        "WKAppBot", "Copilot", "Cursor", "Genspark")

    /** What the refusal calls the line, what a good one looks like, and the test for one trimmed line. */
    private class Line(val name: String, val example: String, val matches: (String) -> Boolean)

    // The forms of `judge` in pr-duties.js: letter case is ignored, a value may stand in backticks.
    private val SPEC = Regex("Spec:[ \\t]*`?([^`]*?)`?", RegexOption.IGNORE_CASE)
    private val SPEC_SKILL = Regex("(?:wkappbot )?skill (?:read )?([A-Za-z0-9_.-]+)", RegexOption.IGNORE_CASE)
    private val SPEC_PATH = Regex("(?!/|[A-Za-z]:|https?:)[A-Za-z0-9_.@/-]*[A-Za-z0-9_-]\\.[A-Za-z0-9]{1,8}(?:#\\S+)?")
    /** The line may end in the keep option with its quoted sentence, the form a private repository asks for. */
    private val REF = Regex("Ref:[ \\t]*`?wkappbot skill read (?!ID\\b)[A-Za-z0-9_.-]+`?(?:[ \\t]+--keep[ \\t]+(?:'.*'|\".*\"))?`?",
        RegexOption.IGNORE_CASE)
    private val APP = Regex("[-\u2013\u2014][ \\t]*(.+)")
    private val HIDDEN = Regex("<!--[\\s\\S]*?-->")

    private fun spec(line: String): Boolean {
        val value = SPEC.matchEntire(line)?.groupValues?.get(1) ?: return false
        SPEC_SKILL.matchEntire(value)?.let { return !it.groupValues[1].equals("ID", ignoreCase = true) }
        return SPEC_PATH.matches(value)
    }

    private val LINES = listOf(
        Line("Spec line (\"Spec: PATH\" or \"Spec: skill ID\")", "Spec: skill on-load", ::spec),
        Line("App Name line (\"- App Name\", one of ${APPS.joinToString(", ")})", "- Claude Code") { line ->
            APP.matchEntire(line)?.let { m -> APPS.any { it.equals(m.groupValues[1], ignoreCase = true) } } == true
        },
        Line("Ref line (\"Ref: wkappbot skill read ID\")", "Ref: wkappbot skill read on-load") { REF.matches(it) },
    )

    /** The body this call would give a pull request, or null when it gives none. A create without a body gives an empty one. */
    fun body(tool: String, args: JSONObject, argv: List<String>): String? {
        if (tool == "github_create_pull_request") return args.opt("body") as? String ?: ""
        if (tool == "github_update_pull_request") return args.opt("body") as? String
        if (tool != "wkappbot_cli") return null
        val own = if (argv.firstOrNull() == "gh") GhShape.typed(argv) ?: return null else argv
        if (own.size != 5 || own.take(2) != listOf("git", "github")) return null
        val json = runCatching { JSONObject(own[4]) }.getOrNull() ?: return null
        return when (own[2]) {
            "pr-create" -> json.opt("body") as? String ?: ""
            "pr-update" -> json.opt("body") as? String
            else -> null
        }
    }

    /** null when the body may be sent, else why not. */
    fun refusal(body: String): String? {
        val present = body.replace(HIDDEN, "").split('\n').map { it.trim() }
        val missing = LINES.filter { line -> present.none(line.matches) }
        if (missing.isEmpty()) return null
        return "This pull request was NOT sent. Missing: ${missing.joinToString("; ") { it.name }}. " +
            "Add each on a line of its own, for example:\n${missing.joinToString("\n") { it.example }}"
    }
}
