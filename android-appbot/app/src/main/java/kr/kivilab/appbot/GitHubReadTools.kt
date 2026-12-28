package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/** Named MCP aliases for public GitHub operations, reusing the normal AppBot CLI gate. */
internal object GitHubReadTools {
    private const val JOBS = "github_fetch_workflow_run_jobs"
    private const val RUNS = "github_fetch_commit_workflow_runs"
    private const val PR = "github_fetch_pr"
    val names = setOf(JOBS, RUNS, PR)
    private val repoPattern = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val shaPattern = Regex("[A-Fa-f0-9]{7,40}")
    private val eventPattern = Regex("[a-z][a-z0-9_]{0,63}")

    fun schemas(): List<JSONObject> = names.map { name ->
        val second = when(name) { JOBS -> "run_id"; RUNS -> "commit_sha"; else -> "pr_number" }
        val props = JSONObject().put("repo_full_name", JSONObject().put("type","string"))
            .put(second, JSONObject().put("type", if (name == RUNS) "string" else "integer"))
        if (name == RUNS) props.put("event", JSONObject().put("type", "string"))
        if (name != PR) GitHubPaging.schema(props)
        val desc = when(name) {
            JOBS -> "Fetch jobs for the latest attempt of a public GitHub Actions workflow run."
            RUNS -> "Fetch public GitHub Actions workflow runs for a commit, optionally filtered by event."
            else -> "Fetch a public GitHub pull request."
        }
        JSONObject().put("name",name).put("description",desc)
            .put("inputSchema",JSONObject().put("type","object").put("properties",props)
                .put("required",JSONArray(listOf("repo_full_name",second))).put("additionalProperties",false))
            .put("annotations",JSONObject().put("readOnlyHint",true).put("destructiveHint",false).put("openWorldHint",true))
    }

    fun argv(name: String, a: JSONObject): List<String>? {
        val second = when(name) { JOBS -> "run_id"; RUNS -> "commit_sha"; PR -> "pr_number"; else -> return null }
        val keys = setOf("repo_full_name",second) + (if (name == RUNS) setOf("event") else emptySet()) +
            (if (name == PR) emptySet() else setOf("page","per_page"))
        if (a.keys().asSequence().any { it !in keys }) return null
        val repo = a.opt("repo_full_name") as? String ?: return null
        val value = if (name == RUNS) a.opt(second) as? String ?: return null else when (val raw = a.opt(second)) {
            is Int -> raw.toString()
            is Long -> raw.toString()
            else -> return null
        }
        val cmd = when(name) {
            JOBS -> listOf("git","actions","jobs",repo,value)
            RUNS -> listOf("git","actions","commit-runs",repo,value)
            else -> listOf("git","pr","view",repo,value)
        }
        val event = if (name == RUNS && a.has("event") && !a.isNull("event"))
            a.opt("event") as? String ?: return null else null
        val paging = GitHubPaging.options(a) ?: return null
        return ((if (event == null) cmd else cmd + listOf("--event",event)) + paging).takeIf { route(it) != null }
    }

    data class Route(val path: String, val arrayKey: String? = null)
    fun owns(argv: List<String>) = argv.take(3) in setOf(listOf("git","actions","jobs"),listOf("git","actions","commit-runs"),listOf("git","pr","view"))
    internal fun route(full: List<String>): Route? {
        val (argv, paging) = GitHubPaging.split(full) ?: return null
        if (!owns(argv) || argv.size !in setOf(5,7)) return null
        if (argv[2] == "view" && full.size != argv.size) return null
        val repo = argv[3]
        if (!repoPattern.matches(repo) || repo.substringAfter('/') in setOf(".","..")) return null
        val value = argv[4]
        if (argv[2] == "commit-runs") {
            if (!shaPattern.matches(value)) return null
            if (argv.size == 7 && (argv[5] != "--event" || !eventPattern.matches(argv[6]))) return null
            return Route("/repos/$repo/actions/runs?head_sha=$value" + if (argv.size == 7) "&event=${argv[6]}" else "", "workflow_runs")
        }
        if (argv.size != 5 || !Regex("[1-9][0-9]{0,18}").matches(value) || value.toLongOrNull() == null) return null
        return if (argv[2] == "jobs") Route("/repos/$repo/actions/runs/$value/jobs?filter=latest","jobs")
            else Route("/repos/$repo/pulls/$value")
    }

    fun call(argv: List<String>, fetch: (String) -> Pair<Int,JSONObject?> = { PublicSdkActions.getJson(it, 4 * 1024 * 1024) }): JSONObject {
        val route = route(argv) ?: return error("invalid_arguments")
        fun failure(code: Int) = error(when(code) {
            401,403,429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status",code)
        route.arrayKey?.let { key ->
            val pages = try { GitHubPaging.collect(route.path, key, GitHubPaging.split(argv)!!.second, fetch) }
                catch (e: GitHubPaging.Failure) { return e.status?.let(::failure) ?: error(e.error.orEmpty()) }
            return pages.mark(JSONObject().put(key, GitHubTrim.rows(pages.rows)))
        }
        val (code, body) = try { fetch(route.path) } catch (_: java.io.IOException) {
            return error("github_network_error")
        } catch (_: org.json.JSONException) {
            return error("github_invalid_response")
        }
        if (code != 200) return failure(code)
        if (body == null) return error("github_invalid_response")
        if (body.optLong("number") != argv[4].toLong() || !body.has("title")) return error("github_invalid_response")
        return JSONObject().put("pull_request",GitHubTrim.row(body)).put("display_title",body.optString("title"))
            .put("display_url",body.optString("html_url")).put("title",body.optString("title")).put("url",body.optString("html_url"))
    }
    private fun error(s: String) = JSONObject().put("error",s)
}
