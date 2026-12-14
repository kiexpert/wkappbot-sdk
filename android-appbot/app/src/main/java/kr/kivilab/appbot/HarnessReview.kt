package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * The past-call review (owner order 2026-12-14, prototype: WARN ONLY). Each time an AI calls the AppBot MCP, the harness looks back over that caller's
 * earlier tool-call records and, when one matches a harness block or warn rule, the MCP answer gets a warning. Nothing is blocked and nobody is disciplined.
 *
 * The rules and the matching live in the signed JS core (core.review, from services/wksig/src/harness-review.js): this file only ROUTES there. It reads
 * the records, remembers per record stream the offset it last evaluated (persisted next to the session file, so a restart never re-evaluates or
 * re-warns), sends only the rows after that offset, and attaches the core's warning text to the answer. With no core (or a core without review) nothing
 * is evaluated and the offset stays where it was, so those rows are reviewed once a core can.
 */

/** Where the review stands in one record stream: segment n (1-based: the rotated `<base>.1.jsonl`, `<base>.2.jsonl`, ..., then the active `<base>.jsonl`) and the byte offset in it. */
data class ReviewCursor(val segment: Int, val offset: Long) {
    fun json(): JSONObject = JSONObject().put("segment", segment).put("offset", offset)
    companion object {
        fun from(o: JSONObject?): ReviewCursor? = o?.let { runCatching { ReviewCursor(it.getInt("segment"), it.getLong("offset")) }.getOrNull() }
    }
}

/** One record stream the harness reviews. Today: the caller's own AppBot session log. The planned export of Duet/helper session rows plugs in as another source. */
interface ReviewSource {
    /** Stable name of the stream: the key of its saved offset. */
    val id: String
    /** The complete rows after [cursor] (null: from the start), about [maxBytes] at most, and the cursor after the last complete row read. */
    fun readSince(cursor: ReviewCursor?, maxBytes: Long): Pair<List<JSONObject>, ReviewCursor>
}

/**
 * A segmented append-only JSONL the way SessionLog writes it. At its size cap SessionLog renames the active file to the next free `<base>.<n>.jsonl`,
 * so the active file is always segment (rotated count + 1) and a saved (segment, offset) keeps pointing at the same bytes after a rotation.
 * A trailing line without its newline is not read yet (it is still being written).
 */
class SegmentedJsonlSource(override val id: String, private val dir: File, private val base: String) : ReviewSource {
    private fun rotatedCount(): Int { var n = 0; while (File(dir, "$base.${n + 1}.jsonl").isFile) n++; return n }
    private fun fileOf(segment: Int, rotated: Int) = if (segment <= rotated) File(dir, "$base.$segment.jsonl") else File(dir, "$base.jsonl")

    override fun readSince(cursor: ReviewCursor?, maxBytes: Long): Pair<List<JSONObject>, ReviewCursor> {
        val rotated = rotatedCount()
        var seg = (cursor?.segment ?: 1).coerceAtLeast(1)
        var off = (cursor?.offset ?: 0L).coerceAtLeast(0L)
        if (seg > rotated + 1) { seg = rotated + 1; off = 0L } // files were removed under us: start the active file over
        val rows = ArrayList<JSONObject>()
        var budget = maxBytes.coerceAtLeast(1L)
        while (true) {
            val f = fileOf(seg, rotated)
            val len = if (f.isFile) f.length() else 0L
            if (off > len) off = 0L // the file was replaced by a shorter one: its bytes are new
            if (off < len && budget > 0) {
                val want = minOf(len - off, budget)
                var buf = read(f, off, want)
                var end = buf.lastIndexOf('\n'.code.toByte()) + 1
                if (end == 0 && off + want < len) { buf = read(f, off, len - off); end = buf.lastIndexOf('\n'.code.toByte()) + 1 } // one line longer than the budget: read it whole
                if (seg <= rotated && off + buf.size >= len) end = buf.size // a rotated segment is final: its last line counts even without a newline
                if (end > 0) {
                    String(buf, 0, end, Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
                        .forEach { line -> runCatching { JSONObject(line) }.getOrNull()?.let(rows::add) }
                    off += end; budget -= end
                }
                if (off < len) break // budget spent, or only a partial last line is left
            }
            if (seg <= rotated && off >= len) { seg++; off = 0L; continue } // a rotated segment is complete: go on to the next
            break
        }
        return rows to ReviewCursor(seg, off)
    }

    private fun read(f: File, from: Long, n: Long): ByteArray {
        val buf = ByteArray(n.toInt())
        RandomAccessFile(f, "r").use { it.seek(from); it.readFully(buf) }
        return buf
    }
}

/** The saved offsets of one caller session: `{"v":1,"streams":{"<source id>":{"segment":n,"offset":o}}}`, replaced atomically. */
class ReviewOffsets(private val file: File) {
    fun load(): MutableMap<String, ReviewCursor> {
        val out = HashMap<String, ReviewCursor>()
        val s = runCatching { JSONObject(file.readText()).optJSONObject("streams") }.getOrNull() ?: return out
        s.keys().forEach { k -> ReviewCursor.from(s.optJSONObject(k))?.let { out[k] = it } }
        return out
    }
    fun save(m: Map<String, ReviewCursor>) {
        val streams = JSONObject(); m.forEach { (k, v) -> streams.put(k, v.json()) }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(JSONObject().put("v", 1).put("streams", streams).toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}

/** What one review found: the core's warning text ("" when nothing matched) and its warnings, for the harness_review row. */
data class ReviewOutcome(val evaluated: Int, val text: String, val warnings: JSONArray)

object HarnessReview {
    /** At most this many bytes of new records per call; the rest is reviewed on the next calls. */
    const val MAX_BYTES_PER_CALL = 512L * 1024
    /** Extra rule files on the device (any `## harness:<type> <regex>` lines), added to the core's default rules. */
    private const val MAX_RULE_BYTES = 256 * 1024

    private fun hasToolUse(row: JSONObject): Boolean {
        val c = row.optJSONObject("message")?.optJSONArray("content") ?: return false
        return (0 until c.length()).any { c.optJSONObject(it)?.optString("type") == "tool_use" }
    }

    /**
     * Reviews the rows of [sources] after their saved offsets with [evaluate] (the core: input JSON -> answer JSON, or null when no core can).
     * Saves the new offsets only after the core answered, so an unevaluated row is never skipped and an evaluated one is never evaluated again.
     * Never throws: any failure means no warning.
     */
    @Synchronized
    fun run(sources: List<ReviewSource>, offsets: ReviewOffsets, ruleTexts: List<String>, maxBytes: Long = MAX_BYTES_PER_CALL,
            evaluate: (JSONObject) -> JSONObject?): ReviewOutcome? = runCatching {
        val saved = offsets.load()
        val next = HashMap(saved)
        val rows = JSONArray()
        for (s in sources) {
            val (r, c) = s.readSince(saved[s.id], maxBytes)
            r.filter(::hasToolUse).forEach { rows.put(it) }
            next[s.id] = c
        }
        if (next == saved) return@runCatching null // nothing new in any stream
        if (rows.length() == 0) { offsets.save(next); return@runCatching null } // only rows with no tool call (init, results, verdicts): nothing to judge
        val answer = evaluate(JSONObject().put("rows", rows).put("ruleTexts", JSONArray(ruleTexts)).put("platform", "android"))
            ?: return@runCatching null // no core decided: keep the offsets, review these rows later
        offsets.save(next)
        ReviewOutcome(answer.optInt("evaluated", 0), answer.optString("text"), answer.optJSONArray("warnings") ?: JSONArray())
    }.getOrNull()

    /** The device's extra rule texts: every `*.md` under [dir], sorted by name, up to [MAX_RULE_BYTES] in all. */
    fun ruleTexts(dir: File): List<String> {
        var left = MAX_RULE_BYTES
        return (dir.listFiles()?.filter { it.isFile && it.name.endsWith(".md") }?.sortedBy { it.name } ?: emptyList()).mapNotNull { f ->
            if (f.length() > left) null else runCatching { f.readText() }.getOrNull()?.also { left -= f.length().toInt() }
        }
    }

    /** The JSON-RPC reply with the warning appended as one more text block of its result. A reply with no result (an error) is left as it is. */
    fun attach(reply: JSONObject?, text: String): JSONObject? {
        if (reply == null || text.isEmpty()) return reply
        val content = reply.optJSONObject("result")?.optJSONArray("content") ?: return reply
        content.put(JSONObject().put("type", "text").put("text", text))
        return reply
    }
}
