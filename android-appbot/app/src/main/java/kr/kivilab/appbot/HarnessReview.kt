package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * The harness gate on AppBot MCP calls (owner orders 2026-12-14). Each time an AI calls the AppBot MCP, BEFORE the requested tool runs, the harness judges
 * that caller's reflex trajectory (every user message, assistant text turn and tool call it can reach, in order) and the incoming call itself against
 * the harness's block and warn rules, and measures each closed turn (stop-blocking, intent-lock planning; warn only). MODE "warn" (the default) puts the
 * warning at the top of the answer and lets the tool run; MODE "block" refuses the call before the tool runs when a block rule matched, shows the
 * harness's block message verbatim, and keeps refusing until each guard skill it names was read and liked.
 * The mode is the device's own setting (files/harness/review.json, `{"mode":"block"}`); no caller can change it.
 *
 * Roles: the trajectory is RECORDED, stored and pushed under the hippo tool's control (wkhippo in wkappbot-kih; masking happens at its push step).
 * The signed JS core (core.review: services/wksig/src/harness-trail.js + harness-review.js) is the JUDGE: it reads the trajectory streams through the
 * read-only `trail.*` host ops below, keeps only its own judge state (one file per caller session), and answers. This file only ROUTES: it scopes the
 * host ops to the caller session in flight and passes the incoming call through. With no core (or a core without review) nothing is judged and nothing
 * is refused.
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
                // One AppBot row can exceed the normal page size; bound the read and skip corrupt oversized rows.
                if (end == 0 && off + want < len) {
                    buf = read(f, off, minOf(len - off, MAX_ROW_BYTES))
                    val first = buf.indexOf('\n'.code.toByte())
                    end = first + 1
                    if (first < 0 && off + buf.size < len) {
                        val next = skipOversized(f, off + buf.size)
                        if (next == null) break
                        off = next
                        break
                    }
                }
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

    private fun skipOversized(f: File, from: Long): Long? = RandomAccessFile(f, "r").use { source ->
        source.seek(from)
        val block = ByteArray(4096)
        while (true) {
            val start = source.filePointer
            val n = source.read(block)
            if (n < 0) break
            for (i in 0 until n) if (block[i] == '\n'.code.toByte()) return@use start + i + 1
        }
        null
    }

    private companion object { const val MAX_ROW_BYTES = 5L * 1024 * 1024 }

    private fun read(f: File, from: Long, n: Long): ByteArray {
        val buf = ByteArray(n.toInt())
        RandomAccessFile(f, "r").use { it.seek(from); it.readFully(buf) }
        return buf
    }
}

/**
 * The caller session in flight, as the core sees it through the `trail.*` host ops: its hippo-format record [sources] (read only) and the file of the
 * core's judge state. Ops (each answers {"text": JSON, "isError"}):
 *   trail.streams                          -> ["<stream id>", ...]
 *   trail.read {stream, cursor, maxBytes}  -> {"rows":[...], "cursor":{"segment":n,"offset":o}}   (cursor null: from the start)
 *   trail.state.get                        -> the saved judge state object, or null
 *   trail.state.put {state}                -> writes it atomically
 * There is no write op for records: the core never keeps a copy of the trajectory.
 */
class TrailScope(val sources: List<ReviewSource>, private val stateFile: File) {
    fun op(op: String, a: JSONObject): Pair<String, Boolean> = when (op) {
        "trail.streams" -> JSONArray(sources.map { it.id }).toString() to false
        "trail.read" -> {
            val s = sources.firstOrNull { it.id == a.optString("stream") }
            if (s == null) "unknown stream" to true
            else {
                val max = a.optLong("maxBytes", HarnessReview.MAX_BYTES_PER_CALL).coerceIn(1L, HarnessReview.MAX_BYTES_PER_CALL)
                val (rows, c) = s.readSince(ReviewCursor.from(a.optJSONObject("cursor")), max)
                JSONObject().put("rows", JSONArray(rows)).put("cursor", c.json()).toString() to false
            }
        }
        "trail.state.get" -> (runCatching { JSONObject(stateFile.readText()) }.getOrNull()?.toString() ?: "null") to false
        "trail.state.put" -> {
            val st = a.optJSONObject("state")
            if (st == null) "state must be an object" to true
            else {
                stateFile.parentFile?.mkdirs()
                val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
                tmp.writeText(st.toString())
                if (tmp.renameTo(stateFile)) "" to false else {
                    tmp.delete()
                    "could not persist judge state" to true
                }
            }
        }
        else -> "unknown host op: $op" to true
    }
}

/** The incoming call the gate judges before its tool runs. [streamId] is the record stream its row goes to; [recorded] is false for calls never written to it. */
data class GateCall(val streamId: String, val id: String, val name: String, val input: JSONObject, val recorded: Boolean = true, val claudeToolUseId: String? = null) {
    fun json(): JSONObject = JSONObject().put("stream", streamId).put("id", id).put("name", name).put("input", input).put("recorded", recorded)
        .also { o -> claudeToolUseId?.let { o.put("claudeToolUseId", it) } }
}

/** What one gate run found: the core's text ("" when nothing matched), its warnings, and whether the call is refused ([block] only ever true in block mode). */
data class ReviewOutcome(val evaluated: Int, val text: String, val warnings: JSONArray, val mode: String = "warn", val block: Boolean = false,
                         val measure: JSONObject? = null)

/** A decision prepared before recording the incoming call. The session-bound review owns its cursor and debt. */
internal data class PrecheckOutcome(val block: String? = null, val review: ReviewOutcome? = null)

internal object HarnessPrecheck {
    fun check(immediate: HarnessVerdict?, reviewBeforeDispatch: () -> ReviewOutcome?): PrecheckOutcome {
        if (immediate == null) return PrecheckOutcome()
        if (immediate.blocks) return PrecheckOutcome(block = immediate.text.ifEmpty { "blocked by harness" })
        val review = runCatching(reviewBeforeDispatch).getOrNull()
        val block = review?.takeIf { it.block }?.let { Redact.string(it.text).ifBlank { "blocked by harness" } }
        return PrecheckOutcome(block, review)
    }
}

object HarnessReview {
    /** At most this many bytes of new records per stream and call; the rest is judged on the next calls. */
    const val MAX_BYTES_PER_CALL = 512L * 1024
    /** Extra rule files on the device (any `## harness:<type> <regex>` lines), added to the core's default rules. */
    private const val MAX_RULE_BYTES = 256 * 1024

    /** The gate's mode on this device: "block" only when [file] says `{"mode":"block"}`; anything else (missing, unreadable, other) is "warn". */
    fun mode(file: File): String = if (runCatching { JSONObject(file.readText()).optString("mode") }.getOrNull() == "block") "block" else "warn"

    /**
     * The gate: passes the incoming [current] call, the [mode] and the device's rule texts to [evaluate] (the core, with the host ops scoped to the
     * caller session in flight: input JSON -> answer JSON, or null when no core can). The core reads the trajectory and keeps its judge state itself.
     * Never throws: any failure, or an empty answer, means no warning and no refusal (the gate fails open, as the harness core gate does).
     */
    @Synchronized
    fun run(current: GateCall?, mode: String, ruleTexts: List<String>, now: String, evaluate: (JSONObject) -> JSONObject?): ReviewOutcome? = runCatching {
        val input = JSONObject().put("ruleTexts", JSONArray(ruleTexts)).put("platform", "android").put("mode", mode).put("now", now)
            .put("maxBytes", MAX_BYTES_PER_CALL)
        current?.let { input.put("current", it.json()) }
        val answer = evaluate(input) ?: return@runCatching null
        if (!answer.has("mode")) return@runCatching null // the core's gate failed open
        ReviewOutcome(answer.optInt("evaluated", 0), answer.optString("text"), answer.optJSONArray("warnings") ?: JSONArray(), mode,
            mode == "block" && answer.optBoolean("block", false), answer.optJSONObject("measure")) // warn mode never refuses, whatever an answer says
    }.getOrNull()

    /** The device's extra rule texts: every `*.md` under [dir], sorted by name, up to [MAX_RULE_BYTES] in all. */
    fun ruleTexts(dir: File): List<String> {
        var left = MAX_RULE_BYTES
        return (dir.listFiles()?.filter { it.isFile && it.name.endsWith(".md") }?.sortedBy { it.name } ?: emptyList()).mapNotNull { f ->
            if (f.length() > left) null else runCatching { f.readText() }.getOrNull()?.also { left -= f.length().toInt() }
        }
    }

    /** Append an advisory without replacing the primary MCP payload or changing its error state. A reply with no result (an error) is left as it is. */
    fun attach(reply: JSONObject?, text: String): JSONObject? {
        if (reply == null || text.isEmpty()) return reply
        val result = reply.optJSONObject("result") ?: return reply
        val content = result.optJSONArray("content") ?: return reply
        content.put(JSONObject().put("type", "text").put("text", text))
        return reply
    }
}
