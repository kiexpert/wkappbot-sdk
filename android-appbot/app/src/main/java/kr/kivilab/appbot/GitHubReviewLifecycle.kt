package kr.kivilab.appbot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object GitHubReviewLifecycle {
    private enum class Action(val nameMcp:String,val verb:String,val gql:String,val input:String,val draft:Boolean) {
        DRAFT("github_convert_pull_request_to_draft","draft","convertPullRequestToDraft","ConvertPullRequestToDraftInput",true),
        READY("github_mark_pull_request_ready_for_review","ready","markPullRequestReadyForReview","MarkPullRequestReadyForReviewInput",false)
    }
    val names=Action.entries.map{it.nameMcp}.toSet()
    private val slug=Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val id=Regex("[1-9][0-9]{0,18}")
    private val nodeId=Regex("[A-Za-z0-9_+/=-]{3,256}")
    private const val JSON="application/vnd.github+json"
    data class Query(val verb:String,val repo:String,val number:Long)
    fun owns(a:List<String>)=a.take(2)==listOf("git","pr") && Action.entries.any{it.verb==a.getOrNull(2)}
    fun argv(n:String,o:JSONObject):List<String>? {
        if (o.length()!=2) return null
        val a=Action.entries.find{it.nameMcp==n} ?: return null
        val r=o.opt("repository_full_name") as? String ?: return null
        val number=when(val v=o.opt("pr_number")){is Int,is Long->v.toString();else->return null}
        return listOf("git","pr",a.verb,r,number).takeIf { parse(it)!=null }
    }
    fun parse(a:List<String>):Query? {
        if(!owns(a) || a.size!=5 || !slug.matches(a[3]) || a[3].substringAfter('/') in setOf(".","..") || !id.matches(a[4])) return null
        return Query(a[2],a[3],a[4].toLongOrNull() ?: return null)
    }
    fun schemas()=Action.entries.map{ a ->
        JSONObject().put("name",a.nameMcp).put("description",if(a.draft) "Convert a PR to draft." else "Mark a PR ready for review.")
            .put("inputSchema",JSONObject().put("type","object").put("additionalProperties",false)
                .put("required",JSONArray(listOf("repository_full_name","pr_number")))
                .put("properties",JSONObject().put("repository_full_name",JSONObject().put("type","string"))
                    .put("pr_number",JSONObject().put("type","integer"))))
            .put("annotations",JSONObject().put("readOnlyHint",false).put("destructiveHint",false).put("openWorldHint",true))
    }
    private val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(8,TimeUnit.SECONDS).build()
    private fun graphql(body:JSONObject,token:String):GitHubCoreReads.Wire {
        val req=Request.Builder().url("https://api.github.com/graphql").header("Authorization","Bearer $token")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return http.newCall(req).execute().use { res ->
            if(res.code!=200) return@use GitHubCoreReads.Wire(res.code)
            val source=res.body?.source() ?: return@use GitHubCoreReads.Wire(res.code)
            if(source.request(1_048_577)) throw IOException("response limit")
            GitHubCoreReads.Wire(200,bytes=source.readByteArray())
        }
    }
    fun call(q:Query,token:String):JSONObject =
        run(q,{GitHubCoreReads.fixedRead(it,JSON,token)},{graphql(it,token)})
    internal fun run(q:Query,read:(String)->GitHubCoreReads.Wire,apply:(JSONObject)->GitHubCoreReads.Wire):JSONObject {
        val a=Action.entries.find{it.verb==q.verb} ?: return err("invalid_arguments")
        val route="/repos/${q.repo}/pulls/${q.number}"
        var submitted=false
        return try {
            fun row(w:GitHubCoreReads.Wire):JSONObject {
                if(w.status!=200) throw Failure(when(w.status){401,403->"github_access_denied";404->"github_not_found_or_private";else->"github_http_error"},w.status)
                val bytes=w.bytes ?: throw Failure("github_invalid_response")
                if(bytes.size>4*1024*1024) throw Failure("github_invalid_response")
                return JSONObject(bytes.toString(Charsets.UTF_8))
            }
            val before=row(read(route))
            val n=before.optString("node_id")
            if(!matches(before,q,n) || !nodeId.matches(n)) return err("github_pr_identity_mismatch")
            val draft=before.opt("draft") as? Boolean ?: return err("github_invalid_response")
            fun project(o:JSONObject)=GitHubWriteTools.project(GitHubWriteTools.Operation("pr-create",q.repo,"GET",route,JSONObject(),200),o)
            if(draft==a.draft) return project(before)
            if(before.optString("state")!="open" || before.optBoolean("merged")) return err("github_pr_not_open")
            val query="mutation AppBotReview(\$input: ${a.input}!) { ${a.gql}(input: \$input) { pullRequest { id number isDraft } } }"
            val body=JSONObject().put("query",query).put("variables",JSONObject().put("input",JSONObject().put("pullRequestId",n)))
            submitted=true
            val response=row(apply(body))
            if(response.optJSONArray("errors")?.length()?.let { it>0 }==true) return err("github_graphql_operation_unconfirmed")
            val result=response.optJSONObject("data")?.optJSONObject(a.gql)?.optJSONObject("pullRequest")
            if(result==null || result.optString("id")!=n || result.optLong("number")!=q.number || result.opt("isDraft")!=a.draft)
                return err("github_pr_state_unconfirmed")
            val after=row(read(route))
            if(!matches(after,q,n) || after.opt("draft")!=a.draft) return err("github_pr_state_unconfirmed")
            project(after)
        } catch(e:Failure) {
            err(if (submitted) "github_pr_state_unconfirmed" else e.message.orEmpty()).also {
                if(e.status!=null) it.put("http_status",e.status)
            }
        } catch(_:IOException) { err(if(submitted) "github_write_outcome_unknown_verify_before_retry" else "github_network_error") }
          catch(_:org.json.JSONException) { err(if(submitted) "github_pr_state_unconfirmed" else "github_invalid_response") }
    }
    private fun matches(o:JSONObject,q:Query,n:String) = o.optLong("number")==q.number &&
        o.optString("node_id")==n && o.optJSONObject("base")?.optJSONObject("repo")?.optString("full_name")==q.repo
    private class Failure(s:String,val status:Int?=null):Exception(s)
    private fun err(s:String)=JSONObject().put("error",s)
}
