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

    private val SPEC = Regex("Spec: (?:skill +)?(\\S+)")
    private val REF = Regex("Ref: wkappbot skill read (\\S+)")
    private val LINES = listOf(
        Line("Spec line (\"Spec: PATH\" or \"Spec: skill ID\")", "Spec: skill on-load") { line ->
            SPEC.matchEntire(line)?.let { it.groupValues[1] !in setOf("PATH", "ID", "skill") } == true
        },
        Line("App Name line (\"- App Name\", one of ${APPS.joinToString(", ")})", "- Claude Code") { line ->
            line.startsWith("- ") && line.removePrefix("- ") in APPS
        },
        Line("Ref line (\"Ref: wkappbot skill read ID\")", "Ref: wkappbot skill read on-load") { line ->
            REF.matchEntire(line)?.let { it.groupValues[1] != "ID" } == true
        },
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
        val present = body.split('\n').map { it.trim() }
        val missing = LINES.filter { line -> present.none(line.matches) }
        if (missing.isEmpty()) return null
        return "This pull request was NOT sent. Missing: ${missing.joinToString("; ") { it.name }}. " +
            "Add each on a line of its own, for example:\n${missing.joinToString("\n") { it.example }}"
    }
}
