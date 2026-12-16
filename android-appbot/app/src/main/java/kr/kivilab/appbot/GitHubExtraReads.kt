package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** GitHub-only reads: typed MCP → AppBot CLI → existing harness → fixed public API. */
internal object GitHubExtraReads {
    internal data class Spec(val area: String, val verb: String, val id: String, val key: String, val description: String)
    internal val specs = mapOf(
        "github_fetch_issue_comments" to Spec("issue","comments","issue_number","comments","Get the first page of public issue comments."),
        "github_fetch_pr_comments" to Spec("pr","comments","pr_number","comments","Get the first page of public PR conversation comments."),
        "github_list_pull_request_reviews" to Spec("pr","reviews","pr_number","reviews","Get the first page of public PR reviews."),
        "github_list_pr_changed_filenames" to Spec("pr","files","pr_number","filenames","List changed paths on the first page of a public PR."),
        "github_fetch_workflow_job_steps" to Spec("actions","steps","job_id","steps","Get steps for a public Actions job."),
        "github_fetch_workflow_run_artifacts" to Spec("actions","artifacts","run_id","artifacts","Get the first page of public workflow artifacts, optionally filtered by name."),
        "github_get_commit_combined_status" to Spec("commit","combined-status","commit_sha","statuses","Get the first page of combined public commit statuses.")
    )
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val sha = Regex("[A-Fa-f0-9]{7,40}")
    private val id = Regex("[1-9][0-9]{0,18}")
    fun schemas(): List<JSONObject> = specs.map { (name,s) ->
        val props = JSONObject().put("repo_full_name", field("string"))
            .put(s.id,field(if(s.id == "commit_sha") "string" else "integer"))
        if (s.verb == "artifacts") props.put("name",field("string"))
        JSONObject().put("name",name).put("description",s.description)
            .put("inputSchema",JSONObject().put("type","object").put("properties",props)
                .put("required",JSONArray(listOf("repo_full_name",s.id))).put("additionalProperties",false))
            .put("annotations",JSONObject().put("readOnlyHint",true).put("destructiveHint",false).put("openWorldHint",true))
    }
    private fun field(type: String) = JSONObject().put("type",type)
    fun argv(name: String, args: JSONObject): List<String>? {
        val s = specs[name] ?: return null
        val names = if(s.verb == "artifacts") setOf("repo_full_name",s.id,"name") else setOf("repo_full_name",s.id)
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
        return a.takeIf { path(it) != null }
    }
    private fun spec(a: List<String>): Spec? =
        if (a.firstOrNull() != "git") null else specs.values.firstOrNull { a.getOrNull(1) == it.area && a.getOrNull(2) == it.verb }
    fun owns(a: List<String>) = spec(a) != null
    internal fun path(a: List<String>): String? {
        val s = spec(a) ?: return null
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
        val (status,body) = try { fetch(p) } catch (_: java.io.IOException) { return err("github_network_error") }
            catch (_: org.json.JSONException) { return err("github_invalid_response") }
        if(status != 200) return err(when(status){
            401,403,429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status",status)
        val boxed = s.key in setOf("comments","reviews","filenames")
        val rows = body?.optJSONArray(if(boxed) "_items" else s.key) ?: return err("github_invalid_response")
        val out = JSONObject()
        if(s.key == "filenames") {
            val files=JSONArray()
            for(i in 0 until rows.length()) {
                val filename=rows.optJSONObject(i)?.opt("filename") as? String ?: return err("github_invalid_response")
                files.put(filename)
            }
            return out.put("filenames",files)
        }
        if(s.key == "comments") {
            out.put("display_title", "${s.area.uppercase()} #${a[4]} comments")
                .put("display_url","https://github.com/${a[3]}/${if(s.area=="pr") "pull" else "issues"}/${a[4]}")
        }
        return out.put(s.key,rows)
    }
    private fun err(reason: String) = JSONObject().put("error",reason)
}
