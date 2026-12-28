package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/**
 * Anonymous public reads: reactions on issue/PR conversation comments, pull requests and review comments, and repository search.
 * Every route is a fixed GitHub.com path or query built from typed arguments only; no credential, URL or scope qualifier is taken from text.
 */
internal object GitHubPublicReads {
    const val COMMENT_REACTIONS = "github_get_issue_comment_reactions"
    const val PR_REACTIONS = "github_get_pr_reactions"
    const val REVIEW_COMMENT_REACTIONS = "github_get_pr_review_comment_reactions"
    const val SEARCH_REPOSITORIES = "github_search_repositories"
    val names = setOf(COMMENT_REACTIONS, PR_REACTIONS, REVIEW_COMMENT_REACTIONS, SEARCH_REPOSITORIES)
    private val verbs = mapOf(COMMENT_REACTIONS to "comment-reactions", PR_REACTIONS to "pr-reactions",
        REVIEW_COMMENT_REACTIONS to "review-comment-reactions", SEARCH_REPOSITORIES to "search-repositories")
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val login = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")
    private const val MAX_TOP = 100
    private const val SEARCH_DEFAULT = 30

    private fun type(t: String) = JSONObject().put("type", t)
    private fun nullable(t: String) = JSONObject().put("anyOf", JSONArray().put(type(t)).put(type("null")))

    fun schemas(): List<JSONObject> = names.map { name ->
        val props = JSONObject()
        val required = JSONArray()
        val description = when (name) {
            COMMENT_REACTIONS -> "List reactions on a public issue or pull-request conversation comment."
            PR_REACTIONS -> "List reactions on a public pull request."
            REVIEW_COMMENT_REACTIONS -> "List reactions on a public pull request review comment."
            else -> "Search public GitHub repositories; an optional organization narrows the same query."
        }
        if (name == SEARCH_REPOSITORIES) {
            props.put("query", type("string")).put("org", nullable("string")).put("topn", nullable("integer"))
                .put("page", type("integer").put("minimum", 1))
                .put("per_page", nullable("integer").put("minimum", 1).put("maximum", MAX_TOP))
            required.put("query")
        } else {
            val id = if (name == PR_REACTIONS) "pr_number" else "comment_id"
            props.put("repo_full_name", type("string")).put(id, type("integer"))
                .put("page", nullable("integer").put("minimum", 1))
                .put("per_page", nullable("integer").put("minimum", 1).put("maximum", MAX_TOP))
            required.put("repo_full_name").put(id)
        }
        JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props)
                .put("required", required).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))
    }

    /** A validated read: [verb] names the route; [repo] / [number] are a repository read, [query] / [org] a search. */
    data class Query(val verb: String, val args: JSONObject, val repo: String? = null, val number: Long? = null,
                     val query: String? = null, val org: String? = null)

    fun argv(name: String, a: JSONObject): List<String>? {
        val verb = verbs[name] ?: return null
        return listOf("git", "read", verb, a.toString()).takeIf { parse(it) != null }
    }

    fun owns(a: List<String>) = a.take(2) == listOf("git", "read") && a.getOrNull(2) in verbs.values

    private fun positive(v: Any?): Long? = when (v) { is Int -> v.toLong(); is Long -> v; else -> null }?.takeIf { it > 0 }

    fun parse(a: List<String>): Query? {
        if (!owns(a) || a.size != 4 || a[3].length > 4096) return null
        val args = runCatching { JSONObject(a[3]) }.getOrNull() ?: return null
        val name = verbs.entries.first { it.value == a[2] }.key
        args.keys().asSequence().toList().filter(args::isNull).forEach { args.remove(it) }
        val allowed = if (name == SEARCH_REPOSITORIES) setOf("query", "org", "topn", "page", "per_page")
            else setOf("repo_full_name", if (name == PR_REACTIONS) "pr_number" else "comment_id", "page", "per_page")
        if (args.keys().asSequence().any { it !in allowed }) return null
        if (GitHubPaging.options(args) == null) return null
        if (name == SEARCH_REPOSITORIES) {
            val q = args.opt("query") as? String ?: return null
            if (q.isBlank() || q.length > 256 || q.any(Char::isISOControl) || !GitHubPrSearch.safeQuery(q)) return null
            if (args.has("topn") && (positive(args.opt("topn")) ?: return null) > MAX_TOP) return null
            val org = args.opt("org")?.let { (it as? String)?.takeIf { value -> login.matches(value) } ?: return null }
            return Query(a[2], args, query = q, org = org)
        }
        val r = args.opt("repo_full_name") as? String ?: return null
        if (!repo.matches(r) || r.substringAfter('/') in setOf(".", "..")) return null
        val n = positive(args.opt(if (name == PR_REACTIONS) "pr_number" else "comment_id")) ?: return null
        return Query(a[2], args, repo = r, number = n)
    }

    fun call(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        fun err(s: String) = GitHubCoreReads.err(s)
        fun failure(status: Int) = err(when (status) {
            401, 403, 429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status", status)
        return try {
            when (q.verb) {
                "search-repositories" -> search(q, fetch)
                else -> reactions(q, fetch)
            }
        } catch (e: GitHubPaging.Failure) { e.status?.let(::failure) ?: err(e.error.orEmpty()) }
          catch (_: IOException) { err("github_network_error") }
          catch (_: org.json.JSONException) { err("github_invalid_response") }
    }

    /** Issue conversation comments, PRs and inline review comments each expose reactions on their own bare-array route. */
    private fun reactions(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val path = when (q.verb) {
            "comment-reactions" -> "/repos/${q.repo}/issues/comments/${q.number}/reactions"
            "review-comment-reactions" -> "/repos/${q.repo}/pulls/comments/${q.number}/reactions"
            else -> "/repos/${q.repo}/issues/${q.number}/reactions"
        }
        val request = GitHubPaging.Request(if (q.args.has("page")) q.args.getInt("page") else null,
            if (q.args.has("per_page")) q.args.getInt("per_page") else null)
        val pages = GitHubPaging.collect(path, "_items", request, fetch)
        return pages.mark(JSONObject().put("reactions", GitHubTrim.rows(pages.rows)))
    }

    /** One search page; org is appended as a typed scope qualifier, never taken from the free-text query. */
    private fun search(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val terms = mutableListOf(q.query!!)
        q.org?.let { terms += "org:$it" }
        val topn = if (q.args.has("topn")) q.args.getInt("topn") else null
        val size = when {
            q.args.has("per_page") -> q.args.getInt("per_page")
            topn != null -> minOf(topn, MAX_TOP)
            else -> SEARCH_DEFAULT
        }
        val page = if (q.args.has("page")) q.args.getInt("page") else 1
        val path = "/search/repositories?q=" + URLEncoder.encode(terms.joinToString(" "), "UTF-8") +
            "&per_page=$size&page=$page"
        val (status, body) = fetch(path)
        if (status != 200) throw GitHubPaging.Failure(null, status)
        if (body == null) throw GitHubPaging.Failure("github_invalid_response", null)
        val items = body.optJSONArray("items") ?: throw GitHubPaging.Failure("github_invalid_response", null)
        val rows = JSONArray()
        for (i in 0 until items.length()) {
            if (topn != null && rows.length() >= topn) break
            val row = items.optJSONObject(i) ?: throw GitHubPaging.Failure("github_invalid_response", null)
            if (row.opt("full_name") !is String) throw GitHubPaging.Failure("github_invalid_response", null)
            rows.put(GitHubTrim.row(row))
        }
        val incomplete = body.optBoolean("incomplete_results")
        val total = body.optLong("total_count", items.length().toLong())
        return JSONObject().put("repositories", rows).put("total_count", total).put("returned_count", rows.length())
            .put("truncated", incomplete || total > rows.length()).put("incomplete_results", incomplete)
    }
}
