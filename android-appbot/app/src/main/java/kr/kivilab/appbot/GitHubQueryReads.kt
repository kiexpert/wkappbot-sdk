package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Repository, commit, file, issue/commit search and review-thread reads. Fixed GitHub.com routes built from typed arguments only. */
internal object GitHubQueryReads {
    private const val REPO = "github_get_repo"
    private const val COMMIT = "github_fetch_commit"
    private const val FILE = "github_fetch_file"
    private const val ISSUES = "github_list_recent_issues"
    private const val SEARCH_ISSUES = "github_search_issues"
    private const val SEARCH_COMMITS = "github_search_commits"
    private const val THREADS = "github_list_pull_request_review_threads"
    const val RECENT = "recent-issues"
    private val verbs = mapOf(REPO to "repo", COMMIT to "commit", FILE to "file", ISSUES to RECENT,
        SEARCH_ISSUES to "search-issues", SEARCH_COMMITS to "search-commits", THREADS to "review-threads")
    val names = verbs.keys
    private val slug = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val login = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")
    private val sha = Regex("[A-Fa-f0-9]{7,40}")
    private val selectors = listOf("repository_full_name", "repository_id", "repository_url")
    private const val MAX_REPOS = 5
    private const val MAX_TOP = 100

    /** [repo] is the single named repository of a read; [repos] / [ids] are search scopes. */
    data class Query(val verb: String, val args: JSONObject, val repo: String?, val repos: List<String>, val ids: List<Long>) {
        val isSearch get() = verb.startsWith("search-")
        /** The one repository an owner credential may be used for; a search over anything wider stays anonymous. */
        val ownerRepo get() = if (isSearch) repos.singleOrNull()?.takeIf { ids.isEmpty() && !args.has("org") } else repo
    }

    private fun type(t: String) = JSONObject().put("type", t)
    private fun nullable(t: String) = JSONObject().put("anyOf", JSONArray().put(type(t)).put(type("null")))
    private fun choice(vararg v: String) = JSONObject().put("anyOf",
        JSONArray().put(type("null")).put(type("string").put("enum", JSONArray(v.toList()))))
    private fun scope(t: String) = JSONObject().put("anyOf",
        JSONArray().put(type(t)).put(type("array").put("items", type(t))).put(type("null")))

    private fun props(name: String): Pair<JSONObject, List<String>> = when (name) {
        REPO -> JSONObject().put("repository_full_name", nullable("string")).put("repository_id", nullable("integer"))
            .put("repository_url", nullable("string")) to emptyList()
        COMMIT -> GitHubPaging.schema(JSONObject().put("repo_full_name", type("string")).put("commit_sha", type("string"))) to
            listOf("repo_full_name", "commit_sha")
        FILE -> JSONObject().put("repository_full_name", type("string")).put("path", type("string")).put("ref", nullable("string"))
            .put("encoding", choice("utf-8", "base64")) to listOf("repository_full_name", "path")
        ISSUES -> JSONObject().put("top_k", type("integer")).put("repository_full_name", nullable("string")) to emptyList()
        THREADS -> GitHubPaging.schema(JSONObject().put("repo_full_name", type("string")).put("pr_number", type("integer"))) to
            listOf("repo_full_name", "pr_number")
        else -> JSONObject().put("query", type("string")).put("order", choice("desc", "asc"))
            .put("repository_full_name", scope("string")).put("repository_id", scope("integer")).put("repository_url", scope("string"))
            .put("topn", type("integer")).also {
                if (name == SEARCH_ISSUES) it.put("sort", choice("best-match", "created", "updated", "comments", "reactions", "interactions"))
                    .put("state", choice("open", "closed"))
                else it.put("sort", choice("best-match", "author-date", "committer-date")).put("org", nullable("string"))
            } to listOf("query")
    }

    fun schemas(): List<JSONObject> = names.map { name ->
        val (properties, required) = props(name)
        val description = when (name) {
            REPO -> "Get repository metadata. Supply exactly one of repository name, numeric ID, or GitHub.com URL."
            COMMIT -> "Get one commit with its changed files and patches."
            FILE -> "Read one file (up to 1 MB) from a repository at a branch, tag or commit."
            ISSUES -> "List recently updated issues of one repository; without a repository, of the paired owner's enrolled one."
            SEARCH_ISSUES -> "Search GitHub issues (not pull requests)."
            SEARCH_COMMITS -> "Search GitHub commits."
            else -> "List PR review comment threads. Resolution state is not reported."
        }
        JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(required)).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))
    }

    fun argv(name: String, a: JSONObject): List<String>? {
        val verb = verbs[name] ?: return null
        return listOf("git", "read", verb, a.toString()).takeIf { parse(it) != null }
    }

    fun owns(a: List<String>) = a.take(2) == listOf("git", "read") && a.getOrNull(2) in verbs.values

    private fun validRepo(s: String) = s.takeIf { slug.matches(it) && it.substringAfter('/') !in setOf(".", "..") }
    private fun positive(v: Any?): Long? = when (v) { is Int -> v.toLong(); is Long -> v; else -> null }?.takeIf { it > 0 }
    private fun values(v: Any?): List<Any> = when (v) {
        null, JSONObject.NULL -> emptyList()
        is JSONArray -> (0 until v.length()).map(v::get)
        else -> listOf(v)
    }

    fun parse(a: List<String>): Query? {
        if (!owns(a) || a.size != 4 || a[3].length > 8192) return null
        val args = runCatching { JSONObject(a[3]) }.getOrNull() ?: return null
        val name = verbs.entries.first { it.value == a[2] }.key
        val (properties, required) = props(name)
        args.keys().asSequence().toList().filter(args::isNull).forEach { args.remove(it) }
        if (args.keys().asSequence().any { !properties.has(it) } || required.any { !args.has(it) }) return null
        fun text(k: String) = args.opt(k) as? String
        for (k in listOf("ref", "encoding", "path", "query", "org", "sort", "order", "state", "commit_sha"))
            if (args.has(k) && text(k) == null) return null
        for (k in listOf("sort", "order", "state", "encoding")) {
            val allowed = properties.optJSONObject(k)?.getJSONArray("anyOf")?.getJSONObject(1)?.getJSONArray("enum") ?: continue
            if (args.has(k) && (0 until allowed.length()).none { allowed.getString(it) == text(k) }) return null
        }
        if (GitHubPaging.options(args) == null) return null
        for (k in listOf("top_k", "topn", "pr_number")) if (args.has(k)) {
            val n = positive(args.get(k)) ?: return null
            if (k != "pr_number" && n > MAX_TOP) return null
        }
        val repos = mutableListOf<String>()
        val ids = mutableListOf<Long>()
        for (v in values(args.opt("repository_full_name"))) repos += validRepo(v as? String ?: return null) ?: return null
        for (v in values(args.opt("repo_full_name"))) repos += validRepo(v as? String ?: return null) ?: return null
        for (v in values(args.opt("repository_url"))) repos += GitHubIssueDetails.repoFromUrl(v as? String ?: return null) ?: return null
        for (v in values(args.opt("repository_id"))) ids += positive(v) ?: return null
        val search = a[2].startsWith("search-")
        if (repos.size + ids.size > if (search) MAX_REPOS else 1) return null
        if (a[2] == "repo" && repos.size + ids.size != 1) return null
        if (search) {
            val q = text("query")!!
            if (q.isBlank() || q.length > 256 || q.any(Char::isISOControl) || !GitHubPrSearch.safeQuery(q)) return null
            if (args.has("org") && !login.matches(text("org")!!)) return null
        }
        if (a[2] == "commit" && !sha.matches(text("commit_sha")!!)) return null
        if (a[2] == "file") {
            val path = text("path")!!
            if (path.length !in 1..1024 || path.any(Char::isISOControl) || path.split('/').any { it in setOf("", ".", "..") }) return null
            if (text("ref")?.let { it.length !in 1..255 || it.any(Char::isISOControl) } == true) return null
        }
        return Query(a[2], args, if (search) null else repos.singleOrNull(), if (search) repos else emptyList(), ids)
    }

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun call(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        fun http(status: Int) = GitHubCoreReads.err(when (status) {
            401, 403, 429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status", status)
        fun get(path: String): JSONObject {
            val (status, body) = fetch(path)
            if (status != 200) throw GitHubPaging.Failure(null, status)
            return body ?: throw GitHubPaging.Failure("github_invalid_response", null)
        }
        val request = GitHubPaging.Request(
            if (q.args.has("page")) q.args.getInt("page") else null,
            if (q.args.has("per_page")) q.args.getInt("per_page") else null)
        return try {
            when (q.verb) {
                "repo" -> repository(get(q.repo?.let { "/repos/$it" } ?: "/repositories/${q.ids.single()}"))
                "commit" -> commit(q, request, fetch)
                "file" -> file(q, get("/repos/${q.repo}/contents/" + q.args.getString("path").split('/').joinToString("/", transform = ::encode) +
                    if (q.args.has("ref")) "?ref=" + encode(q.args.getString("ref")) else ""))
                RECENT -> recent(q, fetch)
                "review-threads" -> threads(q, request, fetch)
                else -> search(q, ::get)
            }
        } catch (e: GitHubPaging.Failure) { e.status?.let(::http) ?: GitHubCoreReads.err(e.error.orEmpty()) }
          catch (_: IOException) { GitHubCoreReads.err("github_network_error") }
          catch (_: org.json.JSONException) { GitHubCoreReads.err("github_invalid_response") }
    }

    private val repositoryFields = listOf("id", "name", "full_name", "private", "visibility", "description", "fork", "archived", "disabled",
        "default_branch", "language", "topics", "license", "size", "stargazers_count", "forks_count", "open_issues_count",
        "created_at", "updated_at", "pushed_at", "html_url", "homepage", "has_issues")

    private fun repository(row: JSONObject): JSONObject {
        if (row.opt("full_name") !is String) return GitHubCoreReads.err("github_invalid_response")
        val out = JSONObject()
        repositoryFields.filter(row::has).forEach { out.put(it, row.get(it)) }
        row.optJSONObject("owner")?.let { out.put("owner", GitHubTrim.row(it)) }
        return JSONObject().put("repository", out).put("display_title", row.getString("full_name"))
            .put("display_url", row.optString("html_url"))
    }

    /** Commit files come in pages inside one object; the other fields repeat on every page. */
    private fun commit(q: Query, request: GitHubPaging.Request, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val pages = GitHubPaging.collect("/repos/${q.repo}/commits/${q.args.getString("commit_sha")}", "files", request, fetch)
        val row = pages.first
        if (row.opt("sha") !is String) return GitHubCoreReads.err("github_invalid_response")
        val out = JSONObject(row.toString())
        out.put("files", pages.rows)
        return pages.mark(JSONObject().put("commit", GitHubTrim.row(out)).put("display_url", row.optString("html_url")))
    }

    private fun file(q: Query, row: JSONObject): JSONObject {
        if (row.has("_items")) return GitHubCoreReads.err("github_path_is_a_directory")
        if (row.optString("type") != "file") return GitHubCoreReads.err("github_path_is_not_a_regular_file")
        if (row.optString("encoding") != "base64")
            return GitHubCoreReads.err("github_file_too_large").put("size", row.optLong("size")).put("html_url", row.optString("html_url"))
        val bytes = try { java.util.Base64.getMimeDecoder().decode(row.optString("content")) }
            catch (_: IllegalArgumentException) { return GitHubCoreReads.err("github_invalid_response") }
        val text = if (q.args.optString("encoding") == "base64") null else try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().takeIf { '\u0000' !in it }
        } catch (_: CharacterCodingException) { null }
        return JSONObject().put("content", text ?: java.util.Base64.getEncoder().encodeToString(bytes))
            .put("encoding", if (text != null) "utf-8" else "base64").put("path", row.optString("path"))
            .put("sha", row.optString("sha")).put("size", row.optLong("size")).put("display_url", row.optString("html_url"))
            .put("truncated", false)
    }

    /** The issues endpoint also returns pull requests, so pages are followed until [top] real issues are held. */
    private fun recent(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val top = if (q.args.has("top_k")) q.args.getInt("top_k") else 20
        val issues = JSONArray()
        var more = false
        var page = 1
        while (true) {
            val batch = GitHubPaging.collect("/repos/${q.repo}/issues?state=all&sort=updated&direction=desc", "_items",
                GitHubPaging.Request(page), fetch)
            for (i in 0 until batch.rows.length()) {
                val row = batch.rows.getJSONObject(i)
                if (row.has("pull_request")) continue
                if (issues.length() < top) issues.put(GitHubTrim.row(row)) else more = true
            }
            if (!batch.truncated) break
            if (issues.length() >= top || page >= GitHubPaging.MAX_PAGES) { more = true; break }
            page++
        }
        return JSONObject().put("issues", issues).put("repository_full_name", q.repo)
            .put("returned_count", issues.length()).put("truncated", more)
    }

    private fun threads(q: Query, request: GitHubPaging.Request, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val pages = GitHubPaging.collect("/repos/${q.repo}/pulls/${q.args.getLong("pr_number")}/comments", "_items", request, fetch)
        val byRoot = LinkedHashMap<Long, JSONObject>()
        for (i in 0 until pages.rows.length()) {
            val row = pages.rows.getJSONObject(i)
            val root = row.optLong("in_reply_to_id", 0).takeIf { it > 0 } ?: row.getLong("id")
            val thread = byRoot.getOrPut(root) {
                JSONObject().put("root_comment_id", root).put("path", row.opt("path") ?: JSONObject.NULL)
                    .put("line", row.opt("line") ?: JSONObject.NULL).put("is_resolved", JSONObject.NULL).put("comments", JSONArray())
            }
            thread.getJSONArray("comments").put(GitHubTrim.row(row).also { it.remove("diff_hunk") })
        }
        val list = JSONArray().also { out -> byRoot.values.forEach { out.put(it) } }
        // total_count counts threads here, which is only known when every comment page was read.
        return pages.mark(JSONObject().put("review_threads", list).put("resolution_state_available", false),
            list.length(), if (pages.truncated) null else list.length().toLong())
    }

    private fun search(q: Query, get: (String) -> JSONObject): JSONObject {
        val issues = q.verb == "search-issues"
        val repos = q.repos + q.ids.map { id ->
            validRepo(get("/repositories/$id").optString("full_name")) ?: throw GitHubPaging.Failure("github_invalid_response", null)
        }
        val terms = mutableListOf(q.args.getString("query"))
        if (issues) terms += "is:issue"
        q.args.optString("state").takeIf { it.isNotEmpty() }?.let { terms += "is:$it" }
        repos.forEach { terms += "repo:$it" }
        q.args.optString("org").takeIf { it.isNotEmpty() }?.let { terms += "org:$it" }
        val top = if (q.args.has("topn")) q.args.getInt("topn") else 20
        val sort = q.args.optString("sort").takeIf { it.isNotEmpty() && it != "best-match" }
        val body = get("/search/" + (if (issues) "issues" else "commits") + "?q=" + URLEncoder.encode(terms.joinToString(" "), "UTF-8") +
            "&per_page=$top" + if (sort == null) "" else "&sort=$sort&order=${q.args.optString("order").ifEmpty { "desc" }}")
        val rows = body.optJSONArray("items")?.takeIf { it.length() <= top }
            ?: return GitHubCoreReads.err("github_invalid_response")
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return GitHubCoreReads.err("github_invalid_response")
            val from = if (issues) GitHubIssueDetails.repoFromUrl(row.optString("repository_url"))
                else row.optJSONObject("repository")?.optString("full_name")
            if (issues && row.has("pull_request") || repos.isNotEmpty() && repos.none { it.equals(from, true) })
                return GitHubCoreReads.err("github_invalid_response")
        }
        val total = body.optLong("total_count", rows.length().toLong())
        val incomplete = body.optBoolean("incomplete_results")
        return JSONObject().put(if (issues) "issues" else "commits", GitHubTrim.rows(rows)).put("total_count", total)
            .put("returned_count", rows.length()).put("truncated", incomplete || total > rows.length()).put("incomplete_results", incomplete)
    }
}
