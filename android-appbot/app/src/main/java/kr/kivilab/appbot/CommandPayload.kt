package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Opaque text arguments of typed commands, replaced by a short marker before the command line is handed to the harness.
 *
 * The harness reads a command line as a shell would write it. A word written in single quotes is literal to a shell,
 * but the pinned harness reader drops the quoting before its word rules run, so text inside the quotes is judged as if
 * it were shell syntax. A file written by `wkappbot git file-write` or a comment body passed to `exec gh --body` is
 * data: a Kotlin or Markdown file naturally holds more than ten `{a, b}` groups, and the harness brace-expansion guard
 * then refused the whole call with "a brace expansion too large to read" (2027-01-02, phone 7.14.1004.2303).
 *
 * Only argument positions that carry payload text are masked: every command word, flag, path, repository, number and
 * GraphQL field stays as it was, and the real arguments are still what the app runs (this line is for the gate only).
 * The gates that must read the real text do so on the unmasked arguments: `OwnerGitPreflight` scans the bytes being
 * written and `ExecGhAuth.argsRefusal`/`writeRefusal` judge the real `gh` arguments. Nothing here widens what a command
 * may do.
 */
internal object CommandPayload {
    /** A masked payload: plain ASCII, no shell syntax, with the payload's UTF-8 size kept for the audit line. */
    fun marker(text: String): String = "appbot-text-" + text.toByteArray(Charsets.UTF_8).size

    /**
     * The argv the harness judges for a typed CLI call ([argv] is the real one; the result is only for the gate).
     * Masked: `git file-write FILE CONTENT`, `git file-edit FILE OLD NEW`, `git commit FILE MESSAGE`, and the text
     * flag values of `gh` ([maskGhArgs]). An `exec gh` argv is masked the same way as the bare `gh` argv.
     */
    fun mask(argv: List<String>): List<String> {
        if (argv.isEmpty()) return argv
        if (argv[0] == "git") return when (argv.getOrNull(1)) {
            "file-write" -> maskAt(argv, 3)
            "file-edit" -> maskAt(argv, 3, 4)
            "commit" -> maskAt(argv, 3)
            else -> argv
        }
        if (argv[0] == "gh") return listOf("gh") + maskGhArgs(argv.drop(1))
        if (argv[0] == "exec" && argv.getOrNull(1) == "gh") return argv.take(2) + maskGhArgs(argv.drop(2))
        return argv
    }

    /** The args of a bundled tool as the harness judges them; only `gh` has payload flags. */
    fun maskBundled(tool: String, args: List<String>): List<String> = if (tool == "gh") maskGhArgs(args) else args

    private fun maskAt(argv: List<String>, vararg at: Int): List<String> {
        if (at.any { it >= argv.size }) return argv
        return argv.mapIndexed { i, word -> if (i in at) marker(word) else word }
    }

    /** Long flags whose value is free text in every gh command that has them. */
    private val GH_TEXT_FLAGS = setOf("--body", "--title", "--notes", "--comment")

    /**
     * Short flags that carry the same free text, only for the subcommands where they mean it:
     * `pr|issue create -b/-t`, `pr|issue comment|edit|review -b` (and `issue close -c` is --comment, not masked),
     * `release create -n/-t`.
     */
    private fun ghShortTextFlags(args: List<String>): Set<String> {
        val group = args.getOrNull(0)?.lowercase()
        val sub = args.getOrNull(1)?.lowercase()
        return when (group) {
            "pr", "issue" -> when (sub) {
                "create" -> setOf("-b", "-t")
                "comment", "edit", "review" -> setOf("-b")
                else -> emptySet()
            }
            "release" -> if (sub == "create") setOf("-n", "-t") else emptySet()
            else -> emptySet()
        }
    }

    /** Text fields of a GitHub write body (and of a `gh api` field) that are payloads, not addresses or flags. */
    private val WRITE_TEXT_FIELDS = setOf("body", "comment", "title", "message", "review", "notes", "commit_title", "commit_message")

    /** Keys of `gh api -f/-F key=value` whose value is free text (never `query` or `force`). */
    private val API_TEXT_KEYS = WRITE_TEXT_FIELDS

    /**
     * The `gh` arguments with text values masked: `--body TEXT` / `--body=TEXT` (and the other [GH_TEXT_FLAGS], the
     * short flags of [ghShortTextFlags], attached or not), and `gh api` field values whose key is a payload text field
     * (`-f body=...`, `-F title=...`, `--field=comment=...`). Every other word is kept, including `-f`/`-F` fields of
     * `gh api` that are not text (`query=...` for GraphQL, `force=true`), `-X`, the route, paths and options. Nothing
     * after `--` is read as a flag.
     */
    fun maskGhArgs(args: List<String>): List<String> {
        val short = ghShortTextFlags(args)
        val out = ArrayList<String>(args.size)
        var i = 0
        while (i < args.size) {
            val word = args[i]
            if (word == "--") { out.addAll(args.subList(i, args.size)); break }
            if (word in API_FIELD_FLAGS && i + 1 < args.size) {
                out.add(word)
                out.add(maskApiField(args[i + 1]))
                i += 2
                continue
            }
            if (word.startsWith("--field=") || word.startsWith("--raw-field=")) {
                out.add(word.substringBefore('=') + "=" + maskApiField(word.substringAfter('=')))
                i++
                continue
            }
            val long = GH_TEXT_FLAGS.firstOrNull { word == it || word.startsWith("$it=") }
            if (long != null) {
                if (word == long) {
                    out.add(word)
                    if (i + 1 < args.size) { out.add(marker(args[i + 1])); i++ }
                } else out.add("$long=" + marker(word.substringAfter('=')))
                i++
                continue
            }
            val shortFlag = short.firstOrNull { word == it || word.startsWith(it) }
            if (shortFlag != null) {
                when {
                    word == shortFlag -> {
                        out.add(word)
                        if (i + 1 < args.size) { out.add(marker(args[i + 1])); i++ }
                    }
                    // pflag takes the rest of the word as the value: -bTEXT or -b=TEXT.
                    else -> out.add(shortFlag + marker(word.substring(shortFlag.length).removePrefix("=")))
                }
                i++
                continue
            }
            out.add(word)
            i++
        }
        return out
    }

    private val API_FIELD_FLAGS = setOf("-f", "-F", "--raw-field", "--field")

    /** `key=value` keeps the key and masks only a payload text value; any other field is left as written. */
    private fun maskApiField(word: String): String {
        val at = word.indexOf('=')
        if (at < 1) return word
        val key = word.substring(0, at)
        if (key.removeSuffix("[]") !in API_TEXT_KEYS) return word
        return key + "=" + marker(word.substring(at + 1))
    }


    /**
     * The body of a GitHub write as the harness judges it (`GhShape.line`): comment, review, issue and pull-request
     * text is masked so a long comment with code in it is not read as a shell brace expansion. Inline review comments
     * keep every field (`path`, `line`, `side`) and mask only each `body` leaf. Method, route, numbers, labels, `sha`
     * and `force` are untouched, so the same gh risk floor still judges the call.
     */
    fun maskWriteBody(body: JSONObject): JSONObject {
        val out = JSONObject(body.toString())
        for (key in body.keys().asSequence().toList()) {
            val value = body.opt(key)
            when {
                key in WRITE_TEXT_FIELDS && value is String -> out.put(key, marker(value))
                key == "comments" && value is JSONArray -> out.put(key, maskCommentRows(value))
            }
        }
        return out
    }

    /** Inline review comments (`file_comments`): each row's `body` is payload text, its `path`/`line` are not. */
    private fun maskCommentRows(rows: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i)
            if (row != null && row.opt("body") is String) {
                out.put(JSONObject(row.toString()).put("body", marker(row.getString("body"))))
            } else out.put(rows.opt(i) ?: JSONObject.NULL)
        }
        return out
    }
}
