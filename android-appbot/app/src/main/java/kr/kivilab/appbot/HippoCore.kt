package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * `exec wkhippo ...` on the phone: a read-only question over this app's own recorded session files (`files/sessions`).
 *
 * The desktop `bin/wkhippo.sh` is a wkwrap shim (`powershell ... wkwrap.ps1 wkhippo`), and the tool behind it is Windows
 * PowerShell over the Windows harness stores: neither PowerShell nor wkwrap.ps1 exists on the phone (ExecTool refuses
 * pwsh/powershell). This is the phone-sized read-only stand-in with the same question shape: list the recordings, search
 * their text, count what is there. It reads the transcript files [SessionLog] writes in Claude Code's shape and nothing
 * else. Read-only: nothing is written, deleted, started or fetched.
 *
 * What counts as a session: a `*.jsonl` file directly under `files/sessions/<client>/` that the asking caller owns
 * ([SessionTools.ownedBy], the rule `session_list` uses); another caller's file, or one with no sidecar, stays hidden.
 * Every read stops at its byte bound and never holds more than [MAX_LINE] of a line.
 * Every command but `help` answers one JSON object; `help` (and no arguments) prints [USAGE]. No Android types here, so
 * the JVM unit tests run it.
 */
object HippoCore {
    const val USAGE = "usage: wkhippo <command> [args]\n" +
        "  wkhippo help\n" +
        "  wkhippo stats\n" +
        "  wkhippo list [--limit N] [--offset N]\n" +
        "  wkhippo search <words...> [--limit N]\n" +
        "Read-only: reads this app's recorded session files (files/sessions); nothing is written, deleted or fetched."
    const val READ_ONLY = "wkhippo on this phone is read-only and refused that verb: use help | stats | list | search."
    const val LIST_DEFAULT = 20
    const val LIST_MAX = 100
    const val SEARCH_DEFAULT = 20
    const val SEARCH_MAX = 100
    const val SNIPPET_MAX = 200
    const val MAX_FILES = 400
    const val SEARCH_BYTES = 16L * 1024 * 1024
    const val STATS_BYTES = 64L * 1024 * 1024
    /** A line longer than this many bytes is not searched; only its first [MAX_LINE] bytes are ever held. */
    const val MAX_LINE = 256 * 1024
    private const val TOOL_USE = "\"type\":\"tool_use\""
    private const val TOOL_RESULT = "\"type\":\"tool_result\""

    /** The answer text and whether it is a failure. Unknown or missing verbs answer the usage, never a guess. */
    fun run(root: File, argv: List<String>, callerKey: String?): Pair<String, Boolean> {
        val head = argv.firstOrNull()?.lowercase() ?: return USAGE to true
        return when (head) {
            "help", "--help", "-h" -> USAGE to false
            "stats" -> if (argv.size == 1) stats(root, callerKey) else USAGE to true
            "list" -> list(root, argv.drop(1), callerKey)
            "search" -> search(root, argv.drop(1), callerKey)
            else -> READ_ONLY to true
        }
    }

    /**
     * Every session file [callerKey] may see: `<root>/<client>/<name>.jsonl` whose owner sidecar names it (`<id>.owner`, also for
     * rotated `<id>.<n>.jsonl`), newest first. A file whose name is not a plain session name is never opened.
     */
    fun sessions(root: File, callerKey: String?): List<File> {
        val folders = root.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return folders.flatMap { d ->
            d.listFiles()?.filter { f ->
                f.isFile && f.name.endsWith(".jsonl") && SESSION_NAME.matches(f.name) && SessionTools.ownedBy(f, callerKey)
            } ?: emptyList()
        }.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.parentFile.name }.thenBy { it.name })
    }
    private val SESSION_NAME = Regex("^[A-Za-z0-9._-]{1,128}$")

    private fun list(root: File, args: List<String>, callerKey: String?): Pair<String, Boolean> {
        var limit = LIST_DEFAULT
        var offset = 0
        var i = 0
        while (i < args.size) {
            val n = args.getOrNull(i + 1)?.toIntOrNull() ?: return USAGE to true
            when (args[i]) {
                "--limit" -> limit = n.coerceIn(1, LIST_MAX)
                "--offset" -> offset = n.coerceAtLeast(0)
                else -> return USAGE to true
            }
            i += 2
        }
        val all = sessions(root, callerKey)
        val from = offset.coerceIn(0, all.size)
        val page = all.subList(from, minOf(from + limit, all.size))
        val out = JSONArray()
        var bytes = 0L
        var truncated = false
        for (f in page) {
            var rows = 0L
            val scan = runCatching { scan(f, STATS_BYTES - bytes) { line, _ -> if (line.isNotBlank()) rows++; true } }.getOrNull()
            bytes += scan?.bytes ?: 0
            if (scan?.more == true) truncated = true // the rows of this file are counted up to the bound only
            out.put(JSONObject().put("client", f.parentFile.name).put("file", f.name).put("bytes", f.length())
                .put("rows", rows).put("modifiedAt", f.lastModified()))
        }
        val answer = JSONObject().put("ok", true).put("total", all.size).put("sessions", out)
        if (truncated) answer.put("truncated", true)
        if (from + page.size < all.size) answer.put("nextOffset", from + page.size)
        return answer.toString() to false
    }

    private fun search(root: File, args: List<String>, callerKey: String?): Pair<String, Boolean> {
        var limit = SEARCH_DEFAULT
        val words = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a == "--limit") {
                limit = (args.getOrNull(i + 1)?.toIntOrNull() ?: return USAGE to true).coerceIn(1, SEARCH_MAX)
                i += 2
            } else if (a.startsWith("--")) return USAGE to true
            else { words.add(a); i++ }
        }
        val query = words.joinToString(" ").trim()
        if (query.isEmpty()) return USAGE to true
        val hits = JSONArray()
        var matches = 0
        var files = 0
        var bytes = 0L
        var truncated = false
        val all = sessions(root, callerKey)
        var full = false
        for (f in all.take(MAX_FILES)) {
            if (bytes >= SEARCH_BYTES) { truncated = true; break }
            files++
            var lineNo = 0
            val scan = runCatching {
                scan(f, SEARCH_BYTES - bytes) { line, cut ->
                    lineNo++
                    if (cut) truncated = true
                    if (cut || line.isBlank()) return@scan true
                    val at = line.indexOf(query, ignoreCase = true)
                    if (at < 0) return@scan true
                    matches++
                    hits.put(JSONObject().put("client", f.parentFile.name).put("file", f.name).put("line", lineNo)
                        .put("snippet", snippet(line, at, query.length)))
                    full = matches >= limit
                    !full
                }
            }.getOrNull()
            bytes += scan?.bytes ?: 0
            if (scan?.more == true) truncated = true
            if (full) { truncated = true; break }
        }
        if (!full && all.size > MAX_FILES) truncated = true
        val sc = JSONObject().put("files", files).put("bytes", bytes)
        return JSONObject().put("ok", true).put("query", query).put("matches", matches).put("hits", hits)
            .put("truncated", truncated).put("scanned", sc).toString() to false
    }

    /** Up to [SNIPPET_MAX] characters around the match, with an ellipsis when the line goes on either side. */
    private fun snippet(line: String, at: Int, length: Int): String {
        val start = (at - 60).coerceAtLeast(0)
        val end = (at + length + 100).coerceAtMost(line.length)
        val text = line.substring(start, end).take(SNIPPET_MAX)
        return (if (start > 0) "…" else "") + text + (if (end < line.length || text.length < end - start) "…" else "")
    }

    private fun stats(root: File, callerKey: String?): Pair<String, Boolean> {
        val byClient = LinkedHashMap<String, LongArray>() // sessions, bytes, rows, toolUse, toolResult
        var bytes = 0L
        var truncated = false
        for (f in sessions(root, callerKey)) {
            if (bytes >= STATS_BYTES) { truncated = true; break }
            val c = byClient.getOrPut(f.parentFile.name) { LongArray(5) }
            c[0]++
            c[1] += f.length()
            var rows = 0L
            var use = 0L
            var result = 0L
            // a cut line is counted in the part that is held, and the answer says it is not whole
            val scan = runCatching {
                scan(f, STATS_BYTES - bytes) { line, cut ->
                    if (cut) truncated = true
                    if (line.isNotBlank()) {
                        rows++
                        use += count(line, TOOL_USE)
                        result += count(line, TOOL_RESULT)
                    }
                    true
                }
            }.getOrNull()
            bytes += scan?.bytes ?: 0
            if (scan?.more == true) truncated = true
            c[2] += rows
            c[3] += use
            c[4] += result
        }
        val clients = JSONArray()
        val total = LongArray(5)
        for ((name, c) in byClient) {
            for (k in 0 until 5) total[k] += c[k]
            clients.put(counts(JSONObject().put("client", name), c))
        }
        return JSONObject().put("ok", true).put("clients", clients).put("total", counts(JSONObject(), total))
            .put("truncated", truncated).toString() to false
    }

    private fun counts(o: JSONObject, c: LongArray): JSONObject = o.put("sessions", c[0]).put("bytes", c[1])
        .put("rows", c[2]).put("toolUse", c[3]).put("toolResult", c[4])

    private fun count(line: String, word: String): Long {
        var n = 0L
        var at = line.indexOf(word)
        while (at >= 0) { n++; at = line.indexOf(word, at + word.length) }
        return n
    }

    private class Scan(val bytes: Long, val more: Boolean)

    /**
     * Streams at most [budget] bytes of [f] and hands each line to [line] until it answers false; `cut` says the line went
     * on past [MAX_LINE] bytes and the rest of it was skipped unheld. [Scan.more] says the budget ended before the file.
     */
    private fun scan(f: File, budget: Long, line: (String, Boolean) -> Boolean): Scan {
        val buffer = ByteArray(8192)
        var held = ByteArray(8192)
        var length = 0
        var cut = false
        var read = 0L
        fun emit(): Boolean {
            val end = if (length > 0 && held[length - 1] == '\r'.code.toByte()) length - 1 else length
            val go = line(String(held, 0, end, Charsets.UTF_8), cut)
            length = 0
            cut = false
            return go
        }
        f.inputStream().use { input ->
            while (read < budget) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), budget - read).toInt())
                if (n < 0) break
                read += n
                for (i in 0 until n) {
                    val b = buffer[i]
                    if (b == '\n'.code.toByte()) {
                        if (!emit()) return Scan(read, false)
                    } else if (length < MAX_LINE) {
                        if (length == held.size) held = held.copyOf(minOf(held.size * 2, MAX_LINE))
                        held[length++] = b
                    } else cut = true
                }
            }
        }
        val more = read >= budget && f.length() > read
        if (length > 0) { if (more) cut = true; emit() }
        return Scan(read, more)
    }
}
