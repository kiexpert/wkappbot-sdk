package kr.kivilab.appbot

import org.json.JSONArray

/**
 * What one sign-in run saw, so that one real sign-in teaches what GitHub's pages hold: for each page its path, its
 * buttons and whether they were disabled, and the word each script answered. Never a field value, a length, a code or
 * an account name. The lines live in the main process's memory for the last run only; `git status` shows them.
 */
internal object OwnerSignInTrace {
    private const val MAX_LINES = 120
    private val lines = ArrayDeque<String>()
    private var run: String? = null

    /** Adds [line] of [ofRun]; a new run starts an empty list. A repeat of the last line is not added again. */
    @Synchronized fun add(ofRun: String, line: String) {
        if (ofRun != run) { run = ofRun; lines.clear() }
        val safe = line.take(400)
        if (lines.lastOrNull() == safe) return
        lines.addLast(safe)
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized fun last(): List<String> = lines.toList()

    private val named = setOf("orgs", "users", "enterprises")

    /** The path alone (no host, query or fragment): a segment that names somebody or holds digits is hidden. */
    fun path(path: String?): String {
        val parts = (path ?: return "[off-site]").substringBefore('?').substringBefore('#').split('/')
        return parts.mapIndexed { i, s ->
            if (s.any(Char::isDigit) || '@' in s || i > 0 && parts[i - 1] in named && s.isNotEmpty()) "[hidden]" else s
        }.joinToString("/")
    }

    /** A button's text. An address or digits hide it whole; whoever follows "as" is hidden. */
    fun label(text: String): String {
        val t = text.trim().replace(Regex("\\s+"), " ")
        if ('@' in t || t.any(Char::isDigit)) return "[hidden]"
        return t.replace(Regex("(?i)\\bas .+$"), "as [hidden]").take(40)
    }

    /** The visible buttons as `[text, disabled]` pairs, as a JSON string. Reads no field. */
    fun buttonsScript(): String = "(function(){return JSON.stringify([].slice.call(document.querySelectorAll('button,input[type=submit]'))" +
        ".filter(function(b){return b.getClientRects().length>0}).slice(0,12)" +
        ".map(function(b){return [(b.textContent||'').trim()||(b.value||'').trim(),!!b.disabled]}))})()"

    /** The line for the answer a WebView hands back for [buttonsScript]. */
    fun buttonsLine(raw: String?): String = runCatching {
        val pairs = JSONArray(JSONArray("[$raw]").getString(0))
        (0 until pairs.length()).joinToString(", ", "buttons: ") {
            val pair = pairs.getJSONArray(it)
            "\"${label(pair.getString(0))}\"" + if (pair.getBoolean(1)) " (disabled)" else ""
        }
    }.getOrDefault("buttons: unread")
}
