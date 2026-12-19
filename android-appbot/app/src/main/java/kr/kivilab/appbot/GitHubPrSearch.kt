package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/** Read-only search of public GitHub PRs. Never passes user-supplied URLs to the HTTP client. */
internal object GitHubPrSearch {
    const val NAME = "github_search_prs"
    private val route = listOf("git", "pr", "search")
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val owner = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")
    private val url = Regex("https://(?:www\\.)?github\\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/?")
    private val repoApi = "https://api.github.com/repos/"
    private val filters = setOf("query", "repository_full_name", "repository_url", "repository_id", "org", "state", "sort", "order", "topn")
    private const val BODY_LIMIT = 4 * 1024 * 1024
    private const val MAX_REPOS = 5

    private data class Search(
        val query: String, val repos: Set<String>, val ids: Set<Long>, val org: String?,
        val state: String?, val sort: String?, val order: String?, val limit: Int
    )

    fun schema(): JSONObject = GitHubPendingTools.contract(NAME)
        .put("description", "Search public GitHub pull requests. GitHub.com only; up to five repository scopes and 100 results.")
        .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))

    fun argv(a: JSONObject): List<String>? = (route + a.toString()).takeIf { parse(it) != null }

    fun owns(argv: List<String>) = argv.take(3) == route

    private fun validRepo(name: String): String? =
        name.takeIf { repo.matches(it) && it.substringAfter('/') !in setOf(".", "..") }

    private fun values(input: Any?): List<Any> = when (input) {
        null, JSONObject.NULL -> emptyList()
        is JSONArray -> {
            require(input.length() in 1..MAX_REPOS)
            (0 until input.length()).map(input::get)
        }
        else -> listOf(input)
    }

    private fun exactLong(value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException("integer required")
    }

    private fun parse(argv: List<String>): Search? {
        if (!owns(argv) || argv.size != 4 || argv[3].length > 8192) return null
        return try {
            val a = JSONObject(argv[3])
            require(a.keys().asSequence().all { it in filters })
            val query = (a.get("query") as? String ?: return null).trim()
            require(query.length in 1..256 && query.none(Char::isISOControl))
            val names = values(a.opt("repository_full_name")).map {
                validRepo(it as? String ?: return null) ?: return null
            }
            val urls = values(a.opt("repository_url")).map {
                val candidate = url.matchEntire(it as? String ?: return null)?.groupValues?.get(1) ?: return null
                validRepo(candidate) ?: return null
            }
            val ids = values(a.opt("repository_id")).map(::exactLong).toSet()
            val repos = (names + urls).map { it.lowercase() }.toSet()
            require(repos.size + ids.size <= MAX_REPOS && ids.all { it > 0 })
            fun optional(name: String): String? = if (a.isNull(name)) null else
                a.get(name) as? String ?: throw IllegalArgumentException("string required")
            val org = optional("org")
            require(org == null || owner.matches(org))
            val state = optional("state")
            require(state == null || state in setOf("open", "closed", "all"))
            val sort = optional("sort")
            require(sort == null || sort in setOf("best-match", "created", "updated", "comments", "reactions", "interactions"))
            val order = optional("order")
            require(order == null || order in setOf("asc", "desc"))
            val limit = if (!a.has("topn")) 20 else exactLong(a.get("topn")).takeIf { it in 1..100 }?.toInt() ?: return null
            Search(query, repos, ids, org, state, sort, order, limit)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    fun call(argv: List<String>, fetch: (String) -> Pair<Int, JSONObject?> =
        { PublicSdkActions.getJson(it, BODY_LIMIT) }): JSONObject {
        val search = parse(argv) ?: return err("invalid_arguments")
        return try {
            val scopes = search.repos.toMutableSet()
            for (id in search.ids) {
                val (status, result) = fetch("/repositories/$id")
                if (status != 200) return httpError(status)
                val response = result ?: return err("github_invalid_response")
                val name = (response.opt("full_name") as? String)?.let(::validRepo)
                    ?.takeIf { (response.opt("id") as? Number)?.toLong() == id && response.opt("private") == false }
                    ?: return err("github_invalid_response")
                scopes += name.lowercase()
            }
            val qualifiers = mutableListOf("is:pr")
            search.org?.let { qualifiers += "org:$it" }
            search.state?.takeUnless { it == "all" }?.let { qualifiers += "is:$it" }
            scopes.forEach { qualifiers += "repo:$it" }
            val query = URLEncoder.encode((listOf(search.query) + qualifiers).joinToString(" "), "UTF-8")
            val sort = search.sort?.takeUnless { it == "best-match" }?.let { "&sort=$it" }.orEmpty()
            val order = search.order?.let { "&order=$it" }.orEmpty()
            val (status, body) = fetch("/search/issues?q=$query&per_page=${search.limit}$sort$order")
            if (status != 200) return httpError(status)
            val rows = body?.optJSONArray("items") ?: return err("github_invalid_response")
            val total = body.opt("total_count") as? Number ?: return err("github_invalid_response")
            val incomplete = body.opt("incomplete_results") as? Boolean ?: return err("github_invalid_response")
            if (rows.length() > search.limit || total.toLong() < rows.length()) return err("github_invalid_response")
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: return err("github_invalid_response")
                val remoteRepo = (row.opt("repository_url") as? String)?.takeIf { it.startsWith(repoApi) }
                    ?.removePrefix(repoApi)?.let(::validRepo)?.lowercase() ?: return err("github_invalid_response")
                if (row.optJSONObject("pull_request") == null ||
                    (scopes.isNotEmpty() && remoteRepo !in scopes) ||
                    (search.org != null && !remoteRepo.substringBefore('/').equals(search.org, ignoreCase = true)) ||
                    (search.state in setOf("open", "closed") && row.opt("state") != search.state)
                ) return err("github_invalid_response")
            }
            JSONObject().put("items", rows).put("total_count", total).put("incomplete_results", incomplete)
        } catch (_: IOException) {
            err("github_network_error")
        } catch (_: JSONException) {
            err("github_invalid_response")
        }
    }

    private fun err(reason: String) = JSONObject().put("error", reason)

    private fun httpError(status: Int) = err(when (status) {
        401, 403, 429 -> "github_access_denied_or_rate_limited"
        404 -> "github_not_found_or_private"
        422 -> "github_invalid_search"
        in 300..399 -> "github_redirect_refused"
        else -> "github_http_error"
    }).put("http_status", status)
}
