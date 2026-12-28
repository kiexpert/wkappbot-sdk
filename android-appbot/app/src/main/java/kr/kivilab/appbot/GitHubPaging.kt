package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Bounded page following for GitHub list reads. A short list is always marked `truncated`, never returned silently. */
internal object GitHubPaging {
    const val PER_PAGE = 100
    const val MAX_PAGES = 10
    private const val DEADLINE_MS = 25_000L
    private const val MAX_PAGE_NUMBER = 1000

    /** Caller-chosen paging. With [page] set, exactly that page is read; otherwise pages are followed up to [MAX_PAGES]. */
    data class Request(val page: Int? = null, val perPage: Int? = null)

    class Result(val rows: JSONArray, val first: JSONObject, val total: Long?, val nextPage: Int?, val reason: String?) {
        val truncated get() = reason != null
        /** Adds total_count / returned_count / truncated (and next_page, truncation_reason when cut) to a reply. */
        fun mark(out: JSONObject, returned: Int = rows.length(), knownTotal: Long? = total): JSONObject {
            out.put("total_count", knownTotal ?: JSONObject.NULL).put("returned_count", returned).put("truncated", truncated)
            if (truncated) out.put("next_page", nextPage ?: JSONObject.NULL).put("truncation_reason", reason)
            return out
        }
    }

    /** A failure of the first page: [status] is the provider status, or null for transport / parse errors named by [error]. */
    class Failure(val error: String?, val status: Int?) : Exception(error)

    fun schema(props: JSONObject): JSONObject = props
        .put("page", JSONObject().put("type", "integer").put("minimum", 1))
        .put("per_page", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", PER_PAGE))

    /** Named arguments to argv options; null when a value is not an integer in range. */
    fun options(a: JSONObject): List<String>? {
        val out = mutableListOf<String>()
        for ((key, flag, max) in listOf(Triple("page", "--page", MAX_PAGE_NUMBER), Triple("per_page", "--per-page", PER_PAGE))) {
            if (!a.has(key) || a.isNull(key)) continue
            val n = when (val v = a.opt(key)) { is Int -> v.toLong(); is Long -> v; else -> return null }
            if (n < 1 || n > max) return null
            out += listOf(flag, n.toString())
        }
        return out
    }

    /** Removes a trailing `--page N` / `--per-page N` from argv; null when one is malformed or repeated. */
    fun split(argv: List<String>): Pair<List<String>, Request>? {
        var rest = argv
        var page: Int? = null
        var perPage: Int? = null
        while (rest.size >= 2 && rest[rest.size - 2] in setOf("--page", "--per-page")) {
            val flag = rest[rest.size - 2]
            val n = rest.last().takeIf { Regex("[1-9][0-9]{0,3}").matches(it) }?.toInt() ?: return null
            if (flag == "--page") { if (page != null || n > MAX_PAGE_NUMBER) return null; page = n }
            else { if (perPage != null || n > PER_PAGE) return null; perPage = n }
            rest = rest.dropLast(2)
        }
        return rest to Request(page, perPage)
    }

    /** [key] names the row array in each page body ("_items" for endpoints that answer a bare array). */
    fun collect(path: String, key: String, request: Request, fetch: (String) -> Pair<Int, JSONObject?>,
                millis: () -> Long = { System.nanoTime() / 1_000_000 }): Result {
        val size = request.perPage ?: PER_PAGE
        val start = request.page ?: 1
        val all = JSONArray()
        var first: JSONObject? = null
        var page = start
        var total: Long? = null
        val began = millis()
        fun done(next: Int?, reason: String?) = Result(all, first!!,
            total ?: if (reason == null && start == 1) all.length().toLong() else null, next, reason)
        while (true) {
            val (body, rows) = try {
                val (status, body) = fetch(path + (if ('?' in path) "&" else "?") + "per_page=$size&page=$page")
                if (status != 200) throw Failure(null, status)
                val rows = body?.optJSONArray(key) ?: throw Failure("github_invalid_response", null)
                body to rows
            } catch (e: Exception) {
                val failure = when (e) {
                    is Failure -> e
                    is IOException -> Failure("github_network_error", null)
                    is org.json.JSONException -> Failure("github_invalid_response", null)
                    else -> throw e
                }
                if (first == null) throw failure
                return done(page, failure.error ?: "http_${failure.status}")
            }
            if (first == null) {
                first = body
                total = if (body.has("total_count")) body.optLong("total_count") else null
            }
            for (i in 0 until rows.length()) all.put(rows.get(i))
            val more = rows.length() > 0 && when {
                body.has("_has_next") -> body.optBoolean("_has_next")
                total != null -> (page - 1).toLong() * size + rows.length() < total!!
                else -> rows.length() >= size
            }
            if (!more) return done(null, null)
            if (request.page != null) return done(page + 1, "single_page_requested")
            if (page - start + 1 >= MAX_PAGES) return done(page + 1, "page_cap")
            if (millis() - began >= DEADLINE_MS) return done(page + 1, "deadline")
            page++
        }
    }
}
