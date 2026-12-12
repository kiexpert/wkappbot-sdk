package kr.kivilab.appbot

import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Read-only renderer shared by the on-device prototype, independent of Android node actions. */
internal object WindowInspectFormatter {
    private const val MAX_NODES = 600
    data class Report(val html: String, val bytes: Int, val omitted: Int)
    private data class Row(val id: Int, val parents: List<Int>, val node: JSONObject) {
        val view get() = node.optString("viewId")
        val label get() = node.optString("text").ifBlank { node.optString("description").ifBlank { view } }
    }
    private data class Candidate(val row: Row, val role: String, val rank: Int, val hits: Int, val distance: Int)
    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    private fun escape(s: String) = s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
        .replace("\"","&quot;").replace("'","&#39;")
    private fun String.utf8() = toByteArray(Charsets.UTF_8).size

    internal fun parseBudget(raw: String): Int {
        val v = raw.trim().lowercase(Locale.ROOT)
        require(v.matches(Regex("[0-9]{1,7}k?"))) { "예산은 1200 또는 4k처럼 입력하세요." }
        val amount = v.removeSuffix("k").toLong() * if (v.endsWith("k")) 1000 else 1
        require(amount >= 256) { "예산은 최소 256바이트예요." }
        return amount.coerceAtMost(30_000).toInt()
    }

    private fun terms(input: String): List<String> = input.lineSequence().flatMap { raw ->
        require(raw.length <= 640) { "남길 문구가 너무 길어요." }
        val v = raw.trim()
        val quoted = v.length >= 2 && v.first() in "\"'" && v.last() == v.first()
        when {
            quoted -> sequenceOf(v.substring(1, v.lastIndex))
            ',' in v && v.none(Char::isWhitespace) -> v.split(',').asSequence()
            else -> sequenceOf(v)
        }
    }.map { norm(it.trim()) }.filter(String::isNotBlank).distinct().take(25).toList().also {
        require(it.size <= 24) { "남길 문구는 24개까지 지정할 수 있어요." }
    }

    private fun rows(root: JSONObject): List<Row> {
        val out = ArrayList<Row>()
        var remaining = MAX_NODES
        fun walk(node: JSONObject, parents: List<Int>) {
            require(remaining-- > 0 && parents.size <= 24) { "창 트리가 검사 범위를 넘었어요." }
            if (node.optBoolean("redacted")) return
            val row = Row(out.size, parents, node)
            out.add(row)
            val a = node.optJSONArray("children") ?: return
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { walk(it, parents + row.id) }
        }
        walk(root, emptyList())
        return out
    }

    private fun rect(a: JSONArray?): List<Int>? {
        val array = a ?: return null
        if (array.length() != 4) return null
        val v = (0..3).map { array.opt(it) as? Int ?: return null }
        return v.takeIf { it.all { n -> n in -100_000..100_000 } && it[2] > it[0] && it[3] > it[1] }
    }

    private fun element(r: Row, role: String, frame: List<Int>?, compact: Boolean = false): String {
        val n = r.node
        val label = escape(r.label.take(if (compact) 45 else 125))
        val bounds = rect(n.optJSONArray("bounds"))
        val attrs = buildString {
            append(" data-n=\"").append(r.id).append("\" data-rel=\"").append(role).append('"')
            if (r.view.isNotEmpty()) append(" data-id=\"").append(escape(r.view.take(if (compact) 80 else 180))).append('"')
            if (r.parents.isNotEmpty()) append(" data-parent=\"").append(r.parents.last()).append('"')
            if (bounds != null) append(" data-bounds=\"").append(bounds.joinToString(",")).append('"')
            if (!compact && bounds != null && frame != null) {
                val l = maxOf(bounds[0], frame[0]); val t = maxOf(bounds[1], frame[1])
                val right = minOf(bounds[2], frame[2]); val bottom = minOf(bounds[3], frame[3])
                if (right > l && bottom > t) {
                    val w = (frame[2] - frame[0]).toDouble(); val h = (frame[3] - frame[1]).toDouble()
                    append(String.format(Locale.ROOT,
                        " style=\"position:absolute;left:%.3f%%;top:%.3f%%;width:%.3f%%;height:%.3f%%\"",
                        100 * (l - frame[0]) / w, 100 * (t - frame[1]) / h,
                        100 * (right - l) / w, 100 * (bottom - t) / h))
                }
            }
            if (n.has("enabled") && !n.optBoolean("enabled")) append(" aria-disabled=\"true\"")
        }
        return when {
            n.optBoolean("editable") -> "<input type=\"text\" readonly$attrs aria-label=\"$label\">"
            n.optBoolean("checkable") -> "<input type=\"checkbox\" disabled" +
                (if (n.optBoolean("checked")) " checked" else "") + "$attrs aria-label=\"$label\">"
            n.optBoolean("clickable") -> "<button type=\"button\"$attrs>$label</button>"
            label.isNotEmpty() -> "<span$attrs>$label</span>"
            else -> "<div$attrs></div>"
        }
    }

    fun inspect(meta: JSONObject, query: String, byId: Boolean, limit: String, keep: String): Report {
        val cap = parseBudget(limit)
        val q = query.trim()
        require(q.isNotBlank() && q.length <= 240) { "타깃의 정확한 이름 또는 뷰 ID를 입력하세요." }
        val rows = rows(meta.getJSONObject("tree"))
        val matches = rows.filter { r ->
            if (byId) r.view == q else listOf(r.node.optString("text"), r.node.optString("description"))
                .any { norm(it) == norm(q) }
        }
        require(matches.size == 1) { if (matches.isEmpty()) "타깃을 찾지 못했어요." else "타깃이 여러 개예요. 뷰 ID로 지정하세요." }
        val target = matches.single()
        val keepers = terms(keep)
        val a = target.parents + target.id
        val ranked = rows.asSequence().filter { it != target }.mapNotNull { r ->
            val b = r.parents + r.id
            val d = a.size + b.size - 2 * a.zip(b).takeWhile { it.first == it.second }.size
            val text = norm(r.label + " " + r.view + " " + r.node.optString("class"))
            val hits = keepers.count { it in text }
            when {
                r.id in target.parents.takeLast(2) -> Candidate(r,"ancestor",0,hits,d)
                hits > 0 -> Candidate(r,"keep",1,hits,d)
                d <= 3 -> Candidate(r,"near",2,hits,d)
                r.label.isNotEmpty() -> Candidate(r,"context",3,hits,d)
                else -> null
            }
        }.sortedWith(compareBy<Candidate> { it.rank }.thenByDescending { it.hits }
            .thenBy { it.distance }.thenBy { it.row.id })
        val frame = rect(meta.optJSONArray("bounds"))
        val ratio = if (frame == null) "" else " style=\"position:relative;overflow:hidden;aspect-ratio:" +
            (frame[2]-frame[0]) + "/" + (frame[3]-frame[1]) + "\""
        val header = "<section aria-label=\"Android accessibility window\"$ratio>\n"
        fun footer(count: Int) = "<small data-omitted=\"$count\" data-source-truncated=\"" +
            meta.optBoolean("truncated") + "\">$count nodes omitted</small></section>"
        var room = cap - header.utf8() - footer(MAX_NODES).utf8()
        val full = element(target, "target", frame) + "\n"
        val primary = if (full.utf8() <= room) full else element(target, "target", frame, true) + "\n"
        require(primary.utf8() <= room) { "타깃을 보존하기에 예산이 너무 작아요." }
        var kept = 1
        val result = StringBuilder(header).append(primary)
        room -= primary.utf8()
        for (c in ranked) {
            val line = element(c.row,c.role,frame) + "\n"
            val size = line.utf8()
            if (size <= room) { result.append(line); room -= size; kept++ }
        }
        val omitted = rows.size - kept
        val html = result.append(footer(omitted)).toString()
        return Report(html,html.utf8(),omitted)
    }

    /** Explicit local sample. No real device data is needed to test the renderer on one phone. */
    fun sample(): JSONObject {
        fun node(id: String, name: String, vararg bounds: Int) = JSONObject().put("viewId","demo:id/$id")
            .put("text",name).put("bounds",JSONArray(bounds.toList()))
        val buttons = JSONArray()
            .put(node("save","저장",30,90,155,150).put("clickable",true))
            .put(node("file","파일 이름",165,90,410,150).put("editable",true))
        val children = JSONArray().put(node("panel","파일 설정",15,65,430,165).put("children",buttons))
            .put(node("keep","권한 설명",30,230,400,270))
            .put(JSONObject().put("redacted",true).put("text","REDACTED_LOCAL_FIXTURE"))
        for (i in 1..40) children.put(node("noise_$i","반복 문구 $i " + "한".repeat(55),15,300+i,420,320+i))
        return JSONObject().put("bounds",JSONArray(listOf(0,0,440,720))).put("truncated",false)
            .put("tree",JSONObject().put("children",children))
    }
}
