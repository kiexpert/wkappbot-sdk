package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Public, exact-repository PR search. No enrollment, credentials or arbitrary API URLs. */
internal object GitHubPrSearch {
    const val NAME = "github_search_prs"
    private val repoPattern = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val options = setOf("--state", "--sort", "--order", "--limit")
    private val sorts = setOf("best-match", "created", "updated", "comments", "reactions", "interactions")
    private val states = setOf("open", "closed", "all")
    private val orders = setOf("asc", "desc")
    private fun field(type: String) = JSONObject().put("type", type)
    fun schema() = JSONObject().put("name", NAME)
        .put("description", "Search public PRs in one exact owner/name repository. No private, global, numeric-ID or URL selectors.")
        .put("inputSchema", JSONObject().put("type", "object").put("additionalProperties", false)
            .put("required", JSONArray(listOf("repository_full_name", "query")))
            .put("properties", JSONObject().put("repository_full_name", field("string")).put("query", field("string"))
                .put("state", field("string").put("enum", JSONArray(states))).put("sort", field("string").put("enum", JSONArray(sorts)))
                .put("order", field("string").put("enum", JSONArray(orders))).put("topn", field("integer"))))
        .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))

    fun owns(a: List<String>) = a.take(3) == listOf("git", "pr", "search")
    fun argv(a: JSONObject): List<String>? {
        if (a.keys().asSequence().any { it !in setOf("repository_full_name", "query", "state", "sort", "order", "topn") }) return null
        val r = a.opt("repository_full_name") as? String ?: return null
        val q = a.opt("query") as? String ?: return null
        val cmd = mutableListOf("git", "pr", "search", r, q)
        for (k in listOf("state", "sort", "order", "topn")) if (a.has(k) && !a.isNull(k)) {
            val value = if (k == "topn") when (val n = a.opt(k)) {
                is Int, is Long -> n.toString()
                else -> return null
            } else a.opt(k) as? String ?: return null
            cmd += listOf(if (k == "topn") "--limit" else "--$k", value)
        }
        return cmd.takeIf { route(it) != null }
    }

    /** No scope or type qualifiers, boolean OR or grouping: the typed arguments alone choose what is searched. */
    internal fun safeQuery(query: String) =
        !(Regex("(?i)(?:^|[^a-z0-9_])(?:repo|org|user|type|is|state):").containsMatchIn(query) ||
            Regex("(?i)\\bOR\\b").containsMatchIn(query) || query.count { it == '"' } % 2 != 0 ||
            query.any { it == '\\' || it == '(' || it == ')' })

    internal data class Route(val repo: String, val path: String, val limit: Int)
    internal fun route(a: List<String>): Route? {
        if (!owns(a) || a.size !in 5..13 || a.size % 2 != 1) return null
        val repo = a[3].takeIf { repoPattern.matches(it) && it.substringAfter('/') !in setOf(".", "..") } ?: return null
        val query = a[4].takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
        // Do not permit repository/global/type qualifiers in the free-text search;
        // the exact repository and PR type are always added from typed parameters.
        if (!safeQuery(query)) return null
        val opt = mutableMapOf<String, String>()
        for (i in 5 until a.size step 2) if (a[i] !in options || opt.put(a[i], a[i+1]) != null) return null
        val state = opt["--state"] ?: "all"
        val sort = opt["--sort"] ?: "best-match"
        val order = opt["--order"] ?: "desc"
        val limit = opt["--limit"]?.toIntOrNull() ?: if ("--limit" in opt) return null else 20
        if (state !in states || sort !in sorts || order !in orders || limit !in 1..100) return null
        val qualifier = "$query repo:$repo is:pr" + if (state == "all") "" else " is:$state"
        val path = "/search/issues?q=" + URLEncoder.encode(qualifier, "UTF-8") + "&per_page=$limit" +
            if (sort == "best-match") "" else "&sort=$sort&order=$order"
        return Route(repo, path, limit)
    }

    fun call(a: List<String>, fetch: (String) -> Pair<Int, JSONObject?> =
        { PublicSdkActions.getJson(it, 4*1024*1024) }): JSONObject {
        val r = route(a) ?: return err("invalid_arguments")
        val (status, body) = try { fetch(r.path) } catch (_: java.io.IOException) { return err("github_network_error") }
            catch (_: org.json.JSONException) { return err("github_invalid_response") }
        if (status != 200) return err(when(status) {
            401,403,429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status", status)
        val rows = body?.optJSONArray("items") ?: return err("github_invalid_response")
        if (rows.length() > r.limit) return err("github_invalid_response")
        val issues = JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return err("github_invalid_response")
            val n = row.optLong("number", -1)
            val expected = "https://github.com/${r.repo}/pull/$n"
            if (n < 1 || !row.has("title") || row.optJSONObject("pull_request") == null ||
                !row.optString("repository_url").equals("https://api.github.com/repos/${r.repo}", true) ||
                !row.optString("html_url").equals(expected, true)) return err("github_invalid_response")
            issues.put(GitHubTrim.row(row).put("display_title", row.optString("title")).put("display_url", expected))
        }
        return JSONObject().put("issues", issues).put("incomplete_results", body.optBoolean("incomplete_results"))
            .put("total_count", body.optLong("total_count", rows.length().toLong()))
            .put("returned_count", rows.length())
            .put("truncated", body.optBoolean("incomplete_results") || body.optLong("total_count", 0) > rows.length())
    }
    private fun err(reason: String) = JSONObject().put("error", reason)
}
