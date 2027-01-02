package kr.kivilab.appbot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Fixed GitHub.com mutations. Only the paired, repo-bound owner credential may call send. */
internal object GitHubWriteTools {
    private data class Spec(val verb:String,val repo:String,val required:Map<String,String>,val optional:Map<String,String> = emptyMap())
    private val table = mapOf(
        "github_request_pull_request_reviewers" to Spec("pr-request-reviewers","repository_full_name",mapOf("pr_number" to "integer"),mapOf("reviewers" to "strings","team_reviewers" to "strings")),
        "github_remove_pull_request_reviewers" to Spec("pr-remove-reviewers","repository_full_name",mapOf("pr_number" to "integer"),mapOf("reviewers" to "strings","team_reviewers" to "strings")),
        "github_add_review_to_pr" to Spec("pr-review","repo_full_name",mapOf("pr_number" to "integer","action" to "string"),mapOf("review" to "string","commit_id" to "string","file_comments" to "review_comments")),
        "github_update_pull_request" to Spec("pr-update","repository_full_name",mapOf("pr_number" to "integer"),mapOf("base_branch" to "string","body" to "string","maintainer_can_modify" to "boolean","state" to "string","title" to "string")),
        "github_update_issue" to Spec("issue-update","repository_full_name",mapOf("issue_number" to "integer"),mapOf("assignees" to "strings","body" to "string","labels" to "strings","milestone" to "integer","state" to "string","state_reason" to "string","title" to "string")),
        "github_label_pr" to Spec("pr-label","repository_full_name",mapOf("pr_number" to "integer","label" to "string")),
        "github_add_issue_labels" to Spec("issue-labels","repository_full_name",mapOf("issue_number" to "integer","labels" to "strings")),
        "github_remove_issue_label" to Spec("issue-label-remove","repository_full_name",mapOf("issue_number" to "integer","label" to "string")),
        "github_add_comment_to_issue" to Spec("comment","repo_full_name",mapOf("pr_number" to "integer","comment" to "string")),
        "github_update_issue_comment" to Spec("comment-update","repo_full_name",mapOf("comment_id" to "integer","comment" to "string")),
        "github_reply_to_review_comment" to Spec("review-reply","repo_full_name",mapOf("pr_number" to "integer","comment_id" to "integer","comment" to "string")),
        "github_create_issue" to Spec("issue-create","repository_full_name",mapOf("title" to "string"),mapOf("body" to "string","assignees" to "strings","labels" to "strings","milestone" to "integer")),
        "github_create_pull_request" to Spec("pr-create","repository_full_name",emptyMap(),mapOf("base" to "string","base_branch" to "string","head" to "string","head_branch" to "string","head_repo" to "string","title" to "string","body" to "string","issue" to "integer","draft" to "boolean","maintainer_can_modify" to "boolean")),
        "github_merge_pull_request" to Spec("pr-merge","repository_full_name",mapOf("pr_number" to "integer"),mapOf("expected_head_sha" to "string","commit_title" to "string","commit_message" to "string","merge_method" to "string")),
        "github_rerun_failed_workflow_run_jobs" to Spec("rerun-failed","repo_full_name",mapOf("run_id" to "integer")),
        "github_rerun_workflow_job" to Spec("rerun-job","repo_full_name",mapOf("job_id" to "integer")),
        "github_update_review_comment" to Spec("review-comment-update","repo_full_name",mapOf("comment_id" to "integer","comment" to "string")),
        "github_add_issue_assignees" to Spec("issue-assignees","repository_full_name",mapOf("issue_number" to "integer","assignees" to "strings")),
        "github_remove_issue_assignees" to Spec("issue-assignees-remove","repository_full_name",mapOf("issue_number" to "integer","assignees" to "strings")),
        "github_lock_issue_conversation" to Spec("issue-lock","repository_full_name",mapOf("issue_number" to "integer"),mapOf("lock_reason" to "string")),
        "github_unlock_issue_conversation" to Spec("issue-unlock","repository_full_name",mapOf("issue_number" to "integer")),
        "github_add_reaction_to_issue_comment" to Spec("issue-comment-reaction","repo_full_name",mapOf("comment_id" to "integer","reaction" to "string")),
        "github_add_reaction_to_pr" to Spec("pr-reaction","repo_full_name",mapOf("pr_number" to "integer","reaction" to "string")),
        "github_add_reaction_to_pr_review_comment" to Spec("review-comment-reaction","repo_full_name",mapOf("comment_id" to "integer","reaction" to "string")),
        "github_remove_reaction_from_issue_comment" to Spec("issue-comment-reaction-remove","repo_full_name",mapOf("comment_id" to "integer","reaction_id" to "integer")),
        "github_remove_reaction_from_pr" to Spec("pr-reaction-remove","repo_full_name",mapOf("pr_number" to "integer","reaction_id" to "integer")),
        "github_remove_reaction_from_pr_review_comment" to Spec("review-comment-reaction-remove","repo_full_name",mapOf("comment_id" to "integer","reaction_id" to "integer"))
    )
    val names = table.keys
    private val REACTIONS = setOf("+1", "-1", "laugh", "confused", "heart", "hooray", "rocket", "eyes")
    private val LOGIN = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")
    private val LOCK_REASONS = setOf("off-topic", "too heated", "resolved", "spam")
    fun schemas(): List<JSONObject> = table.map { (name,s) ->
        val props=JSONObject().put(s.repo,type("string"))
        (s.required+s.optional).forEach { (key,t) ->
            props.put(key,type(t).also { when(key) {
                "merge_method" -> it.put("enum",JSONArray(listOf("merge","squash","rebase")))
                "state" -> it.put("enum",JSONArray(listOf("open","closed")))
                "state_reason" -> it.put("enum",JSONArray(listOf("completed","not_planned","duplicate","reopened")))
                "action" -> it.put("enum",JSONArray(listOf("COMMENT","APPROVE","REQUEST_CHANGES")))
                "reaction" -> it.put("enum",JSONArray(listOf("+1","-1","laugh","confused","heart","hooray","rocket","eyes")))
                "lock_reason" -> it.put("enum",JSONArray(listOf("off-topic","too heated","resolved","spam")))
            } })
        }
        JSONObject().put("name",name).put("description","GitHub repository operation: ${s.verb}. Uses the paired, registered owner repository." +
            if(s.verb=="pr-merge") " expected_head_sha is required: without it nothing is merged and the current head sha is returned." else "")
            .put("inputSchema",JSONObject().put("type","object").put("properties",props)
                .put("required",JSONArray(listOf(s.repo)+s.required.keys)).put("additionalProperties",false))
            .put("annotations",JSONObject().put("readOnlyHint",false).put("destructiveHint",s.verb=="pr-merge").put("openWorldHint",true))
    }
    private val reviewFields = mapOf("body" to "string","path" to "string","line" to "integer","position" to "integer","side" to "string","start_line" to "integer","start_side" to "string")
    private fun type(t:String): JSONObject = when(t) {
        "strings" -> JSONObject().put("type","array").put("items",type("string"))
        "review_comments" -> {
            val props=JSONObject()
            reviewFields.forEach { (key,v) -> props.put(key,type(v)) }
            JSONObject().put("type","array").put("items",JSONObject().put("type","object")
                .put("required",JSONArray(listOf("path","body"))).put("properties",props).put("additionalProperties",false))
        }
        else -> JSONObject().put("type",t)
    }
    private fun valid(value:Any?, t:String):Boolean = when(t) {
        "integer" -> (value is Int || value is Long) && (value as Number).toLong()>0
        "string" -> value is String
        "boolean" -> value is Boolean
        "strings" -> value is JSONArray && (0 until value.length()).all { value.opt(it) is String }
        "review_comments" -> value is JSONArray && (0 until value.length()).all {
            val row=value.optJSONObject(it) ?: return@all false
            row.opt("path") is String && row.opt("body") is String &&
                row.keys().asSequence().all { key -> key in reviewFields &&
                    (key != "body" && key != "path" && row.isNull(key) || valid(row.opt(key),reviewFields.getValue(key))) }
        }
        else -> false
    }
    fun owns(a:List<String>)=a.take(2)==listOf("git","github") && table.values.any { it.verb==a.getOrNull(2) }
    fun argv(name:String,a:JSONObject):List<String>? {
        val s=table[name] ?: return null
        val repo=a.opt(s.repo) as? String ?: return null
        val fields=JSONObject(a.toString()).also { it.remove(s.repo) }
        return listOf("git","github",s.verb,repo,fields.toString()).takeIf { parse(it)!=null }
    }
    internal data class Operation(val verb:String,val repo:String,val method:String,val route:String,val body:JSONObject,val expected:Int)
    internal fun parse(a:List<String>):Operation? {
        if(a.size!=5 || !owns(a) || a[4].length>256*1024) return null
        val r=a[3]
        if(!Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}").matches(r) || r.substringAfter('/') in setOf(".","..")) return null
        val v=a[2]; val s=table.values.first { it.verb==v }
        val b=runCatching { JSONObject(a[4]) }.getOrNull() ?: return null
        if(b.keys().asSequence().any { it !in s.required && it !in s.optional }) return null
        if(s.required.any { !valid(b.opt(it.key),it.value) } || s.optional.any { b.has(it.key) && !b.isNull(it.key) && !valid(b.opt(it.key),it.value) }) return null
        s.optional.keys.filter { b.isNull(it) }.forEach { b.remove(it) }
        val base="/repos/$r"
        fun alias(k:String,alt:String):Boolean {
            if(b.has(k) && b.has(alt) && b.optString(k)!=b.optString(alt)) return false
            val x=b.remove(alt)
            if(!b.has(k) && x!=null) b.put(k,x)
            return b.optString(k).isNotBlank()
        }
        return when(v){
            "comment" -> if(b.optString("comment").isBlank()) null else Operation(v,r,"POST","$base/issues/${b.getLong("pr_number")}/comments",JSONObject().put("body",b.getString("comment")),201)
            "issue-create" -> if(b.optString("title").isBlank()) null else Operation(v,r,"POST","$base/issues",b,201)
            "pr-create" -> if(!alias("base","base_branch") || !alias("head","head_branch") || !b.has("issue") && b.optString("title").isBlank()) null
                else Operation(v,r,"POST","$base/pulls",b,201)
            "pr-merge" -> {
                val n=b.remove("pr_number")
                val expected=b.remove("expected_head_sha") as? String
                if(expected!=null && !Regex("[A-Fa-f0-9]{40}").matches(expected)) return null
                if(b.has("merge_method") && b.optString("merge_method") !in setOf("merge","squash","rebase")) return null
                if(expected!=null) b.put("sha",expected)
                Operation(v,r,"PUT","$base/pulls/$n/merge",b,200)
            }
            "pr-request-reviewers","pr-remove-reviewers" -> {
                val n=b.remove("pr_number")
                if(listOf("reviewers","team_reviewers").all{(b.optJSONArray(it)?.length() ?: 0)==0}) return null
                val removing=v=="pr-remove-reviewers"
                if(removing && !b.has("reviewers")) b.put("reviewers",JSONArray())
                Operation(v,r,if(removing) "DELETE" else "POST","$base/pulls/$n/requested_reviewers",b,if(removing) 200 else 201)
            }
            "pr-review" -> {
                val n=b.remove("pr_number")
                val action=b.remove("action") as String
                if(action !in setOf("COMMENT","APPROVE","REQUEST_CHANGES")) return null
                val message=b.remove("review") as? String
                if(action!="APPROVE" && message.isNullOrBlank()) return null
                val comments=b.remove("file_comments") as? JSONArray
                val commit=b.optString("commit_id")
                if(b.has("commit_id") && !Regex("[A-Fa-f0-9]{40}").matches(commit)) return null
                val payload=b.put("event",action).put("body",message)
                if(comments!=null) {
                    for(i in 0 until comments.length()) {
                        val row=comments.getJSONObject(i)
                        reviewFields.keys.filter{row.isNull(it)}.forEach{row.remove(it)}
                    }
                    payload.put("comments",comments)
                }
                Operation(v,r,"POST","$base/pulls/$n/reviews",payload,200)
            }
            "pr-label" -> {
                val label=b.getString("label")
                if(label.isBlank()) return null
                Operation(v,r,"POST","$base/issues/${b.getLong("pr_number")}/labels",
                    JSONObject().put("labels",JSONArray(listOf(label))),200)
            }
            "issue-labels" -> {
                val n=b.remove("issue_number")
                val labels=b.getJSONArray("labels")
                if(labels.length()==0 || (0 until labels.length()).any { labels.optString(it).isBlank() }) return null
                Operation(v,r,"POST","$base/issues/$n/labels",JSONObject().put("labels",labels),200)
            }
            "issue-label-remove" -> {
                val n=b.remove("issue_number")
                val label=b.getString("label")
                if(label.isBlank() || label.any { it.code < 32 || it.code == 127 }) return null
                Operation(v,r,"DELETE","$base/issues/$n/labels/${java.net.URLEncoder.encode(label,"UTF-8").replace("+","%20")}",JSONObject(),200)
            }
            "comment-update" -> {
                val id=b.remove("comment_id")
                val comment=b.getString("comment")
                if(comment.isBlank()) return null
                Operation(v,r,"PATCH","$base/issues/comments/$id",JSONObject().put("body",comment),200)
            }
            "review-reply" -> {
                val n=b.remove("pr_number"); val id=b.remove("comment_id")
                val comment=b.getString("comment")
                if(comment.isBlank()) return null
                Operation(v,r,"POST","$base/pulls/$n/comments/$id/replies",JSONObject().put("body",comment),201)
            }
            "review-comment-update" -> {
                val id=b.remove("comment_id")
                val comment=b.getString("comment")
                if(comment.isBlank()) return null
                Operation(v,r,"PATCH","$base/pulls/comments/$id",JSONObject().put("body",comment),200)
            }
            "issue-assignees","issue-assignees-remove" -> {
                val n=b.remove("issue_number")
                val who=b.getJSONArray("assignees")
                if(who.length()==0 || (0 until who.length()).any { LOGIN.matches(who.optString(it)).not() }) return null
                val adding=v=="issue-assignees"
                Operation(v,r,if(adding) "POST" else "DELETE","$base/issues/$n/assignees",JSONObject().put("assignees",who),if(adding) 201 else 200)
            }
            "issue-lock","issue-unlock" -> {
                val n=b.remove("issue_number")
                if(v=="issue-unlock") {
                    if(b.length()!=0) return null
                    Operation(v,r,"DELETE","$base/issues/$n/lock",JSONObject(),204)
                } else {
                    if(b.has("lock_reason") && b.optString("lock_reason") !in LOCK_REASONS) return null
                    Operation(v,r,"PUT","$base/issues/$n/lock",b,204)
                }
            }
            "issue-comment-reaction","pr-reaction","review-comment-reaction" -> {
                val content=b.remove("reaction")
                if(content !in REACTIONS) return null
                val route=when(v) {
                    "issue-comment-reaction" -> "$base/issues/comments/${b.remove("comment_id")}/reactions"
                    "pr-reaction" -> "$base/issues/${b.remove("pr_number")}/reactions"
                    else -> "$base/pulls/comments/${b.remove("comment_id")}/reactions"
                }
                if(b.length()!=0) return null
                Operation(v,r,"POST",route,JSONObject().put("content",content),201)
            }
            "issue-comment-reaction-remove","pr-reaction-remove","review-comment-reaction-remove" -> {
                val rid=b.remove("reaction_id")
                val route=when(v) {
                    "issue-comment-reaction-remove" -> "$base/issues/comments/${b.remove("comment_id")}/reactions/$rid"
                    "pr-reaction-remove" -> "$base/issues/${b.remove("pr_number")}/reactions/$rid"
                    else -> "$base/pulls/comments/${b.remove("comment_id")}/reactions/$rid"
                }
                if(b.length()!=0) return null
                Operation(v,r,"DELETE",route,JSONObject(),204)
            }
            "pr-update","issue-update" -> {
                val isPr=v=="pr-update"
                val n=b.remove(if(isPr) "pr_number" else "issue_number")
                if(b.length()==0 || b.has("state") && b.optString("state") !in setOf("open","closed")) return null
                if(b.has("state_reason") && (!b.has("state") || b.optString("state_reason") !in setOf("completed","not_planned","duplicate","reopened"))) return null
                val branch=b.remove("base_branch")
                if(branch!=null) b.put("base",branch)
                Operation(v,r,"PATCH","$base/${if(isPr) "pulls" else "issues"}/$n",b,200)
            }
            "rerun-failed" -> Operation(v,r,"POST","$base/actions/runs/${b.getLong("run_id")}/rerun-failed-jobs",JSONObject(),201)
            else -> Operation(v,r,"POST","$base/actions/jobs/${b.getLong("job_id")}/rerun",JSONObject(),201)
        }
    }
    private val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(8,TimeUnit.SECONDS).build()
    /** A merge without the reviewed head is never sent: the reply names the current head so the caller can confirm it. */
    internal fun headRequired(op:Operation,read:(String)->GitHubCoreReads.Wire):JSONObject {
        val out=error("github_expected_head_sha_required").put("merged",false)
        val head=runCatching {
            val w=read(op.route.removeSuffix("/merge"))
            if(w.status!=200) { out.put("http_status",w.status); null }
            else JSONObject(w.bytes!!.toString(Charsets.UTF_8)).getJSONObject("head").getString("sha")
        }.getOrNull()?.takeIf { Regex("[A-Fa-f0-9]{40}").matches(it) }
        if(head!=null) out.put("head_sha",head)
        return out.put("message",if(head!=null)
            "Nothing was merged. The PR head is $head; review it, then call again with expected_head_sha set to that value."
            else "Nothing was merged. Read the PR head sha and call again with expected_head_sha.")
    }
    internal fun send(op:Operation,token:String):JSONObject {
        if(op.verb=="pr-merge" && !op.body.has("sha"))
            return headRequired(op) { GitHubCoreReads.fixedRead(it,"application/vnd.github+json",token) }
        val req=Request.Builder().url("https://api.github.com${op.route}").header("Authorization","Bearer $token")
            .header("Accept","application/vnd.github+json").header("X-GitHub-Api-Version","2022-11-28")
            .method(op.method,op.body.toString().toRequestBody("application/json".toMediaType())).build()
        return try {
            http.newCall(req).execute().use { res ->
                val code=res.code
                if(code!=op.expected) return error(when(code){
                    401,403 -> "github_access_denied"
                    404 -> "github_not_found_or_no_permission"
                    409 -> "github_conflict_verify_before_retry"
                    429 -> "github_rate_limited"
                    in 300..399 -> "github_redirect_refused"
                    else -> "github_write_rejected"
                }).put("http_status",code)
                if(op.verb.startsWith("rerun-") || op.verb=="pr-label" || op.verb.startsWith("issue-label")) return JSONObject().put("success",true)
                if(op.expected==204) return JSONObject().put("success",true)
                val source=res.body?.source() ?: return error("github_write_response_unconfirmed")
                if(source.request(1_048_577)) return error("github_write_response_unconfirmed")
                project(op,JSONObject(source.readUtf8()))
            }
        } catch (_:Exception) { error("github_write_outcome_unknown_verify_before_retry") }
    }
    internal fun project(op:Operation,b:JSONObject):JSONObject {
        return when(op.verb) {
            "comment" -> if(b.optLong("id")>0) JSONObject().put("id",b.getLong("id")) else error("github_write_response_unconfirmed")
            "comment-update","review-reply","review-comment-update" -> if(b.optLong("id")>0) JSONObject().put("id",b.getLong("id")).put("success",true)
                .also { o -> b.optString("html_url").takeIf { it.isNotBlank() }?.let { o.put("url",it) } }
                else error("github_write_response_unconfirmed")
            "pr-merge" -> if(b.optBoolean("merged")) JSONObject().put("merged",true).put("message",b.optString("message"))
                .put("sha",b.optString("sha")) else error("github_merge_not_confirmed").put("merged",false)
            "pr-review" -> if(b.optLong("id")>0) JSONObject().put("success",true).put("review_id",b.getLong("id"))
                else error("github_write_response_unconfirmed")
            "issue-comment-reaction","pr-reaction","review-comment-reaction" ->
                if(b.optLong("id")>0) JSONObject().put("success",true).put("reaction_id",b.getLong("id")).put("content",b.optString("content"))
                else error("github_write_response_unconfirmed")
            "issue-create","issue-update" -> if(b.optLong("number")>0) JSONObject().put("issue",GitHubTrim.row(b))
                .put("display_title",b.optString("title")).put("display_url",b.optString("html_url"))
                .put("title",b.optString("title")).put("url",b.optString("html_url")) else error("github_write_response_unconfirmed")
            else -> {
                if(b.optLong("number")<=0) return error("github_write_response_unconfirmed")
                val out=JSONObject()
                for(key in listOf("number","title","body","state","draft","mergeable","merged","created_at","updated_at","closed_at","merged_at","merge_commit_sha","additions","deletions","changed_files","commits","requested_reviewers","requested_teams","user"))
                    if(b.has(key)) out.put(if(key=="requested_teams") "requested_team_reviewers" else key,b.opt(key))
                out.put("display_title",b.optString("title")).put("display_url",b.optString("html_url")).put("url",b.optString("html_url"))
                for(key in listOf("user","requested_reviewers","requested_team_reviewers")) out.opt(key)?.let { v ->
                    if(v is JSONObject) out.put(key,GitHubTrim.row(v)) else if(v is JSONArray) out.put(key,GitHubTrim.rows(v))
                }
                for(key in listOf("base","head")) b.optJSONObject(key)?.let { ref ->
                    out.put(key,ref.optString("ref")).put("${key}_sha",ref.optString("sha"))
                }
                b.optJSONObject("head")?.optJSONObject("repo")?.let { repo ->
                    out.put("head_repo_full_name",repo.optString("full_name")).put("head_repo_id",repo.optLong("id"))
                }
                out
            }
        }
    }
    internal fun error(s:String)=JSONObject().put("error",s)
}
