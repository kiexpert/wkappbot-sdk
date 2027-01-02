package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/**
 * Release reads, which the connector's own tool set had no name for (releases were reached only through `exec gh`).
 * `github_list_releases` lists a repository's releases (newest first, paged like every other list read);
 * `github_get_release` reads the latest published release, or the one with a given tag. Public reads with the same
 * paired-owner fallback as the other repository reads; fixed GitHub.com routes built from typed arguments only.
 */
internal object GitHubReleaseReads {
    const val LIST = "github_list_releases"
    const val GET = "github_get_release"
    val names = setOf(LIST, GET)
    private const val LIST_VERB = "list-releases"
    private const val GET_VERB = "get-release"
    private val verbs = mapOf(LIST to LIST_VERB, GET to GET_VERB)
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    /** A release tag: the characters git tags use, no control character, no escape out of the path segment. */
    private val tag = Regex("[A-Za-z0-9_][A-Za-z0-9._/+\\-]{0,199}")

    private fun type(t: String) = JSONObject().put("type", t)
    private fun nullable(t: String) = JSONObject().put("anyOf", JSONArray().put(type(t)).put(type("null")))

    fun schemas(): List<JSONObject> = names.map { name ->
        val props = JSONObject().put("repo_full_name", type("string"))
        val required = JSONArray().put("repo_full_name")
        val description = if (name == LIST) {
            GitHubPaging.schema(props)
            "List a repository's GitHub releases (newest first)."
        } else {
            props.put("tag", nullable("string"))
            "Read one release: the latest published one (404 github_not_found_or_private when the repository has no published release), or the release with the given tag."
        }
        JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props)
                .put("required", required).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))
    }

    fun argv(name: String, a: JSONObject): List<String>? {
        val verb = verbs[name] ?: return null
        return listOf("git", "read", verb, a.toString()).takeIf { parse(it) != null }
    }

    fun owns(a: List<String>) = a.take(2) == listOf("git", "read") && a.getOrNull(2) in verbs.values

    data class Query(val verb: String, val repo: String, val tag: String?, val args: JSONObject)

    private fun validRepo(s: String) = s.takeIf { repo.matches(it) && it.substringAfter('/') !in setOf(".", "..") }

    fun parse(a: List<String>): Query? {
        if (!owns(a) || a.size != 4 || a[3].length > 2048) return null
        val args = runCatching { JSONObject(a[3]) }.getOrNull() ?: return null
        val name = verbs.entries.first { it.value == a[2] }.key
        args.keys().asSequence().toList().filter(args::isNull).forEach { args.remove(it) }
        val allowed = if (name == LIST) setOf("repo_full_name", "page", "per_page") else setOf("repo_full_name", "tag")
        if (args.keys().asSequence().any { it !in allowed }) return null
        val r = validRepo(args.opt("repo_full_name") as? String ?: return null) ?: return null
        if (name == LIST) {
            if (GitHubPaging.options(args) == null) return null
            return Query(a[2], r, null, args)
        }
        val t = args.opt("tag")?.let { (it as? String)?.takeIf { s -> tag.matches(s) } ?: return null }
        return Query(a[2], r, t, args)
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
            if (q.verb == LIST_VERB) list(q, fetch, ::failure) else one(q, fetch, ::failure)
        } catch (e: GitHubPaging.Failure) {
            e.status?.let(::failure) ?: err(e.error.orEmpty())
        } catch (_: IOException) {
            err("github_network_error")
        } catch (_: org.json.JSONException) {
            err("github_invalid_response")
        }
    }

    private fun list(q: Query, fetch: (String) -> Pair<Int, JSONObject?>, failure: (Int) -> JSONObject): JSONObject {
        val request = GitHubPaging.Request(if (q.args.has("page")) q.args.getInt("page") else null,
            if (q.args.has("per_page")) q.args.getInt("per_page") else null)
        val pages = GitHubPaging.collect("/repos/${q.repo}/releases", "_items", request, fetch)
        return pages.mark(JSONObject().put("releases", GitHubTrim.rows(pages.rows)))
    }

    private fun one(q: Query, fetch: (String) -> Pair<Int, JSONObject?>, failure: (Int) -> JSONObject): JSONObject {
        val path = if (q.tag == null) "/repos/${q.repo}/releases/latest"
        else "/repos/${q.repo}/releases/tags/" + URLEncoder.encode(q.tag, "UTF-8").replace("+", "%20")
        val (status, body) = fetch(path)
        if (status != 200) return failure(status)
        if (body == null || body.opt("tag_name") !is String) return GitHubCoreReads.err("github_invalid_response")
        val row = GitHubTrim.row(body)
        return JSONObject().put("release", row).put("tag_name", row.optString("tag_name"))
            .put("url", row.optString("html_url")).put("display_title", body.optString("name").ifBlank { body.optString("tag_name") })
            .put("display_url", row.optString("html_url"))
    }
}
