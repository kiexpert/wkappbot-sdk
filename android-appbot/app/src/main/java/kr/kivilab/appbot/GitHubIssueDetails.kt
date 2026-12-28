package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI

internal object GitHubIssueDetails {
    const val NAME = "github_fetch_issue"
    private const val MEDIA = "application/vnd.github+json"
    private val slug = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val number = Regex("[1-9][0-9]{0,18}")
    private val selectors = listOf("repository_full_name", "repository_id", "repository_url")
    data class Query(val issue: Long, val repo: String? = null, val repoId: Long? = null)
    private fun validSlug(s: String) = slug.matches(s) && s.substringAfter('/') !in setOf(".", "..")
    private fun positive(s: String) = s.takeIf(number::matches)?.toLongOrNull()
    private fun jsonInt(v: Any?): Long? = when (v) {
        is Int -> v.toLong().takeIf { it > 0 }
        is Long -> v.takeIf { it > 0 }
        else -> null
    }
    internal fun repoFromUrl(input: String): String? {
        val u = runCatching { URI(input) }.getOrNull() ?: return null
        if (!u.scheme.equals("https", true) || u.rawUserInfo != null || u.port !in listOf(-1,443)) return null
        val parts = u.rawPath.orEmpty().removePrefix("/").split('/')
        val base = when {
            u.host.equals("github.com", true) -> 0
            u.host.equals("api.github.com", true) && parts.firstOrNull() == "repos" -> 1
            else -> return null
        }
        if (parts.size < base+2) return null
        return (parts[base]+"/"+parts[base+1]).takeIf(::validSlug)
    }

    fun schemas(): List<JSONObject> {
        val props = JSONObject().put("issue_number", JSONObject().put("type","integer").put("minimum",1))
        for(k in selectors) props.put(k, JSONObject().put("type",JSONArray(listOf(if(k=="repository_id") "integer" else "string", "null"))))
        return listOf(JSONObject().put("name",NAME)
            .put("description","Read one GitHub.com issue. Supply exactly one of repository name, numeric ID, or GitHub.com URL.")
            .put("inputSchema",JSONObject().put("type","object").put("additionalProperties",false)
                .put("required",JSONArray(listOf("issue_number"))).put("properties",props))
            .put("annotations",JSONObject().put("readOnlyHint",true).put("destructiveHint",false).put("openWorldHint",true)))
    }
    fun argv(a: JSONObject): List<String>? {
        if (a.keys().asSequence().any { it !in selectors && it != "issue_number" }) return null
        val issue = jsonInt(a.opt("issue_number")) ?: return null
        val key = selectors.filter { a.has(it) && !a.isNull(it) }.singleOrNull() ?: return null
        val target = when(key) {
            "repository_full_name" -> (a.opt(key) as? String)?.takeIf(::validSlug)
            "repository_url" -> (a.opt(key) as? String)?.let(::repoFromUrl)
            else -> jsonInt(a.opt(key))?.let { "id:$it" }
        } ?: return null
        return listOf("git","issue","view",target,issue.toString())
    }
    fun owns(a: List<String>) = a.take(3) == listOf("git","issue","view")
    fun parse(a: List<String>): Query? {
        if (!owns(a) || a.size != 5) return null
        val issue = positive(a[4]) ?: return null
        return if (a[3].startsWith("id:")) Query(issue, repoId=positive(a[3].removePrefix("id:")) ?: return null)
            else Query(issue, repo=a[3].takeIf(::validSlug) ?: return null)
    }
    fun call(q: Query, token: String? = null, boundRepo: String? = null,
             read: (String) -> GitHubCoreReads.Wire = { GitHubCoreReads.fixedRead(it,MEDIA,token) }): JSONObject {
        fun httpFailure(status: Int): JSONObject = GitHubCoreReads.err(when(status) {
            401,403 -> "github_access_denied"
            404 -> "github_not_found_or_private"
            429 -> "github_rate_limited"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status",status)
        fun row(w: GitHubCoreReads.Wire) = JSONObject(w.bytes?.toString(Charsets.UTF_8) ?: throw JSONException("empty"))
        fun invalid() = GitHubCoreReads.err("github_invalid_response")
        return try {
            val repo = q.repo ?: boundRepo?.takeIf(::validSlug) ?: run {
                val response = read("/repositories/${q.repoId}")
                if (response.status != 200) return httpFailure(response.status)
                val meta = row(response)
                if (jsonInt(meta.opt("id")) != q.repoId) return invalid()
                (meta.opt("full_name") as? String)?.takeIf(::validSlug) ?: return invalid()
            }
            if (token != null && (boundRepo == null || repo != boundRepo)) return GitHubCoreReads.err("github_no_matching_current_enrollment")
            val response = read("/repos/$repo/issues/${q.issue}")
            if (response.status != 200) return httpFailure(response.status)
            val issue = row(response)
            val title = issue.opt("title") as? String ?: return invalid()
            if (jsonInt(issue.opt("number")) != q.issue || !repo.equals(
                (issue.opt("repository_url") as? String)?.let(::repoFromUrl),true)) return invalid()
            val url = (issue.opt("html_url") as? String)?.takeIf { repo.equals(repoFromUrl(it),true) }.orEmpty()
            JSONObject().put("issue",GitHubTrim.row(issue)).put("title",title).put("url",url)
                .put("display_title",title).put("display_url",url)
        } catch (_: GitHubCoreReads.Oversize) { GitHubCoreReads.err("github_output_too_large") }
          catch (_: IOException) { GitHubCoreReads.err("github_network_error") }
          catch (_: JSONException) { invalid() }
    }
}
