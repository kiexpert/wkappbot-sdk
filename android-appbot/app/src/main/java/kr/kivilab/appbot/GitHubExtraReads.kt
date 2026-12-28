package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** GitHub-only reads: typed MCP → AppBot CLI → existing harness → fixed public API. */
internal object GitHubExtraReads {
    internal data class Spec(val area: String, val verb: String, val id: String, val key: String, val description: String)
    internal val specs = mapOf(
        "github_fetch_issue_comments" to Spec("issue","comments","issue_number","comments","Get public issue comments."),
        "github_fetch_pr_comments" to Spec("pr","comments","pr_number","comments","Get public PR conversation comments."),
        "github_list_pull_request_reviews" to Spec("pr","reviews","pr_number","reviews","Get public PR reviews."),
        "github_list_pr_changed_filenames" to Spec("pr","files","pr_number","filenames","List changed paths of a public PR."),
        "github_fetch_workflow_job_steps" to Spec("actions","steps","job_id","steps","Get steps for a public Actions job."),
        "github_fetch_workflow_run_artifacts" to Spec("actions","artifacts","run_id","artifacts","Get public workflow artifacts, optionally filtered by name."),
        "github_get_commit_combined_status" to Spec("commit","combined-status","commit_sha","statuses","Get the combined public commit status.")
    )
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val sha = Regex("[A-Fa-f0-9]{7,40}")
    private val id = Regex("[1-9][0-9]{0,18}")
    fun schemas(): List<JSONObject> = specs.map { (name,s) ->
        val props = JSONObject().put("repo_full_name", field("string"))
            .put(s.id,field(if(s.id == "commit_sha") "string" else "integer"))
        if (s.verb == "artifacts") props.put("name",field("string"))
        if (s.verb != "steps") GitHubPaging.schema(props)
        JSONObject().put("name",name).put("description",s.description)
            .put("inputSchema",JSONObject().put("type","object").put("properties",props)
                .put("required",JSONArray(listOf("repo_full_name",s.id))).put("additionalProperties",false))
            .put("annotations",JSONObject().put("readOnlyHint",true).put("destructiveHint",false).put("openWorldHint",true))
    }
    private fun field(type: String) = JSONObject().put("type",type)
    fun argv(name: String, args: JSONObject): List<String>? {
        val s = specs[name] ?: return null
        val names = setOf("repo_full_name",s.id) + (if(s.verb == "artifacts") setOf("name") else emptySet()) +
            (if(s.verb == "steps") emptySet() else setOf("page","per_page"))
        if (args.keys().asSequence().any { it !in names }) return null
        val r = args.opt("repo_full_name") as? String ?: return null
        val n = when(val raw=args.opt(s.id)) {
            is String -> if(s.id=="commit_sha") raw else return null
            is Int,is Long -> if(s.id!="commit_sha") raw.toString() else return null
            else -> return null
        }
        val cmd = listOf("git",s.area,s.verb,r,n)
        val a = if (s.verb=="artifacts" && args.has("name") && !args.isNull("name"))
            cmd + listOf("--name", args.opt("name") as? String ?: return null) else cmd
        val paging = GitHubPaging.options(args) ?: return null
        return (a + paging).takeIf { path(it) != null }
    }
    private fun spec(a: List<String>): Spec? =
        if (a.firstOrNull() != "git") null else specs.values.firstOrNull { a.getOrNull(1) == it.area && a.getOrNull(2) == it.verb }
    fun owns(a: List<String>) = spec(a) != null
    internal fun path(full: List<String>): String? {
        val (a, _) = GitHubPaging.split(full) ?: return null
        val s = spec(a) ?: return null
        if (s.verb == "steps" && full.size != a.size) return null
        if(a.size != 5 && !(s.verb=="artifacts" && a.size==7 && a[5]=="--name")) return null
        val r = a[3]; val n = a[4]
        if(!repo.matches(r) || r.substringAfter('/') in setOf(".","..")) return null
        if(s.id == "commit_sha") { if(!sha.matches(n)) return null }
        else if(!id.matches(n) || n.toLongOrNull() == null) return null
        val suffix = when (s.verb) {
            "comments" -> "/issues/$n/comments"
            "reviews" -> "/pulls/$n/reviews"
            "files" -> "/pulls/$n/files"
            "steps" -> "/actions/jobs/$n"
            "artifacts" -> "/actions/runs/$n/artifacts" + if(a.size==7) {
                val name=a[6].takeIf{it.length in 1..256 && it.none(Char::isISOControl)} ?: return null
                "?name=" + URLEncoder.encode(name,"UTF-8")
            } else ""
            else -> "/commits/$n/status"
        }
        return "/repos/$r$suffix"
    }
    fun call(a: List<String>, fetch: (String) -> Pair<Int,JSONObject?> =
        { PublicSdkActions.getJson(it,4*1024*1024,allowArray=true) }): JSONObject {
        val p = path(a) ?: return err("invalid_arguments")
        val s = spec(a)!!
        fun failure(status: Int) = err(when(status){
            401,403,429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status",status)
        val out = JSONObject()
        if (s.verb == "steps") {
            val (status,body) = try { fetch(p) } catch (_: java.io.IOException) { return err("github_network_error") }
                catch (_: org.json.JSONException) { return err("github_invalid_response") }
            if(status != 200) return failure(status)
            val steps = body?.optJSONArray("steps") ?: return err("github_invalid_response")
            return out.put("steps",GitHubTrim.rows(steps)).put("total_count",steps.length())
                .put("returned_count",steps.length()).put("truncated",false)
        }
        val boxed = s.key in setOf("comments","reviews","filenames")
        val pages = try { GitHubPaging.collect(p, if(boxed) "_items" else s.key, GitHubPaging.split(a)!!.second, fetch) }
            catch (e: GitHubPaging.Failure) { return e.status?.let(::failure) ?: err(e.error.orEmpty()) }
        // A bare-array endpoint has no total: when the list was cut, ask the parent PR / issue for its own count.
        val total = pages.total ?: when {
            s.key == "filenames" -> count("/repos/${a[3]}/pulls/${a[4]}", "changed_files", fetch)
            s.key == "comments" -> count("/repos/${a[3]}/issues/${a[4]}", "comments", fetch)
            else -> null
        }
        if(s.key == "filenames") {
            val files=JSONArray()
            for(i in 0 until pages.rows.length()) {
                val filename=pages.rows.optJSONObject(i)?.opt("filename") as? String ?: return err("github_invalid_response")
                files.put(filename)
            }
            return pages.mark(out.put("filenames",files), knownTotal = total)
        }
        if(s.key == "comments") {
            out.put("display_title", "${s.area.uppercase()} #${a[4]} comments")
                .put("display_url","https://github.com/${a[3]}/${if(s.area=="pr") "pull" else "issues"}/${a[4]}")
        }
        if(s.key == "statuses") for (key in listOf("state","sha")) pages.first.opt(key)?.let { out.put(key,it) }
        return pages.mark(out.put(s.key,GitHubTrim.rows(pages.rows)), knownTotal = total)
    }
    private fun count(path: String, key: String, fetch: (String) -> Pair<Int,JSONObject?>): Long? = runCatching {
        fetch(path).takeIf { it.first == 200 }?.second?.takeIf { it.has(key) }?.getLong(key)
    }.getOrNull()
    private fun err(reason: String) = JSONObject().put("error",reason)
}
