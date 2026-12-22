package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * `AGENT-CLI <model> needs-login ...` lines: a model CLI that ran through `exec Agent.cmd` asks for a login. The phone turns the line into a notice
 * (kind needs_login) for the caller's own session; the one-time code on that line never reaches the notice, a task notice or a transcript. The code travels
 * only the approval-code road: the caller starts `code_wait` and the code is delivered to that flow's owner (PendingCodeFlows). Pure Kotlin.
 */
internal object AgentCliNotices {
    // Two spellings of the same line: the Agent.cmd contract `AGENT-CLI status=needs-login run='codex login --device-auth'` (the model is the first word of the run
    // command) and the short `AGENT-CLI <model> needs-login ...`.
    private val LINE = Regex("""(?m)^[ \t]*AGENT-CLI[ \t]+(status=needs-login|\S+[ \t]+needs-login)\b([^\r\n]*)$""")
    private val RUN = Regex("""\brun=(?:'([^']*)'|"([^"]*)"|(\S+))""")
    private val URLISH = Regex("""https?://\S+""")

    data class Login(val model: String)

    private fun modelOf(kind: String, rest: String): String {
        if (!kind.startsWith("status=")) return kind.substringBefore(' ').substringBefore('\t').take(40)
        val run = RUN.find(rest)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] } }.orEmpty()
        return run.trim().substringBefore(' ').substringAfterLast('/').substringAfterLast('\\').removeSuffix(".cmd").removeSuffix(".exe").lowercase().take(40).ifEmpty { "agent-cli" }
    }

    fun scan(text: String): List<Login> = LINE.findAll(text).map { Login(modelOf(it.groupValues[1], it.groupValues[2])) }.distinct().toList()

    /** What the caller is told: who needs a login and which road carries the code. Never the code, never the login address. */
    fun noticeText(l: Login): String =
        "AGENT-CLI ${l.model} needs a login. The one-time code is not shown here: start code_wait for the service the login page names; the code is delivered to that waiting flow only."

    /** The text with every one-time code (and login address) on needs-login lines masked; the line's own words (the run command) stay. */
    fun redact(text: String): String = LINE.replace(text) { m ->
        val rest = URLISH.replace(m.groupValues[2], "[login-url]") // the address first: it may carry digits that look like a code
        val masked = PendingCodeFlows.extractCode(rest)?.let { c -> rest.replace(c, PendingCodeFlows.redacted(c)) } ?: rest
        "AGENT-CLI ${m.groupValues[1]}$masked"
    }

    /** A tool result with its text parts redacted; the same object when nothing needed it. */
    fun redactResult(result: JSONObject): JSONObject {
        val content = result.optJSONArray("content") ?: return result
        var changed = false
        val out = JSONArray()
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i)
            val text = part?.optString("text").orEmpty()
            if (part != null && part.optString("type") == "text" && LINE.containsMatchIn(text)) {
                changed = true
                out.put(JSONObject(part.toString()).put("text", redact(text)))
            } else out.put(content.opt(i))
        }
        return if (!changed) result else JSONObject(result.toString()).put("content", out)
    }

    /** All text parts of a tool result, joined. */
    fun textOf(result: JSONObject): String {
        val c = result.optJSONArray("content") ?: return ""
        return (0 until c.length()).mapNotNull { c.optJSONObject(it)?.optString("text") }.joinToString("\n")
    }
}
