package kr.kivilab.appbot

import org.json.JSONArray

/** Argument helpers of the MCP tools, shared by the phone's tool bodies and the dispatcher. */
internal object McpArgs {
    /** `args` of wkappbot_cli as argv: a JSON array, or a string split on whitespace with single/double quotes kept as one word. */
    fun argvOf(raw: Any?): List<String> {
        if (raw is JSONArray) return (0 until raw.length()).map { raw.optString(it) }
        val out = ArrayList<String>(); val cur = StringBuilder(); var q = 0.toChar(); var has = false
        for (ch in raw?.toString().orEmpty()) {
            when {
                q != 0.toChar() -> if (ch == q) q = 0.toChar() else cur.append(ch)
                ch == '"' || ch == '\'' -> { q = ch; has = true }
                ch.isWhitespace() -> { if (cur.isNotEmpty() || has) out.add(cur.toString()); cur.clear(); has = false }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty() || has) out.add(cur.toString())
        return out
    }
}
