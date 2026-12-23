package kr.kivilab.appbot

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object GitHubCoreReads {
    const val PR="github_get_pr_info"
    const val LOGS="github_fetch_workflow_job_logs"
    val names=setOf(PR,LOGS)
    private val repo=Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val id=Regex("[1-9][0-9]{0,18}")
    private val azureBlob=Regex("[a-z0-9]{3,24}\\.blob\\.core\\.windows\\.net")
    private const val MAX=4L*1024*1024
    private val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(8,TimeUnit.SECONDS).build()
    data class Target(val isLog:Boolean,val repo:String,val number:Long)
    data class Wire(val status:Int,val location:String?=null,val bytes:ByteArray?=null)

    fun schemas()=names.map { n ->
        val keys=keys(n)
        JSONObject().put("name",n)
            .put("description",if(n==LOGS) "Read an Actions job log by exact job ID." else "Read normalized GitHub.com PR metadata.")
            .put("inputSchema",JSONObject().put("type","object").put("additionalProperties",false)
                .put("required",JSONArray(keys)).put("properties",JSONObject()
                    .put(keys[0],JSONObject().put("type","string")).put(keys[1],JSONObject().put("type","integer"))))
            .put("annotations",JSONObject().put("readOnlyHint",true).put("destructiveHint",false).put("openWorldHint",true))
    }
    private fun keys(n:String)=if(n==LOGS) listOf("repo_full_name","job_id") else listOf("repository_full_name","pr_number")
    fun argv(n:String,a:JSONObject):List<String>? {
        if(n !in names || a.length()!=2) return null
        val k=keys(n)
        val r=a.opt(k[0]) as? String ?: return null
        val num=when(val raw=a.opt(k[1])){is Int,is Long->raw.toString();else->return null}
        return ((if(n==LOGS) listOf("git","actions","logs") else listOf("git","pr","info"))+listOf(r,num))
            .takeIf{parse(it)!=null}
    }
    fun owns(a:List<String>)=a.take(3) in setOf(listOf("git","actions","logs"),listOf("git","pr","info"))
    fun parse(a:List<String>):Target? {
        if(!owns(a)||a.size!=5||!repo.matches(a[3])||a[3].substringAfter('/') in setOf(".","..")||!id.matches(a[4])) return null
        return Target(a[2]=="logs",a[3],a[4].toLongOrNull() ?: return null)
    }
    internal fun logRedirect(s:String?):String? {
        val u=s?.toHttpUrlOrNull() ?: return null
        if(!u.isHttps||u.port!=443||u.username.isNotEmpty()||u.password.isNotEmpty()||u.fragment!=null) return null
        if(u.host!="actions.githubusercontent.com" && !u.host.endsWith(".actions.githubusercontent.com") && !azureBlob.matches(u.host)) return null
        return u.toString()
    }
    fun call(t:Target,token:String?=null,wire:(Request)->Wire=::send):JSONObject {
        val route="/repos/${t.repo}/"+if(t.isLog) "actions/jobs/${t.number}/logs" else "pulls/${t.number}"
        return try {
            val req=Request.Builder().url("https://api.github.com$route")
                .header("Accept","application/vnd.github+json").header("X-GitHub-Api-Version","2022-11-28")
            token?.let{req.header("Authorization","Bearer $it")}
            val first=wire(req.build())
            val redirected = t.isLog && first.status == 302
            val result=if(redirected){
                val url=logRedirect(first.location) ?: return err("github_log_redirect_refused")
                wire(Request.Builder().url(url).build())
            } else first
            if(result.status!=200) return err(when(result.status){
                401,403 -> "github_access_denied"
                404 -> "github_not_found_or_private"
                410 -> "github_job_logs_expired"
                429 -> "github_rate_limited"
                in 300..399 -> "github_redirect_refused"
                else -> "github_http_error"
            }).put("http_status",result.status).also {
                if (t.isLog) it.put("stage", if (redirected) "log_download" else "github_api")
            }
            val bytes=result.bytes ?: return err("github_invalid_response")
            if(bytes.size>MAX)return err("github_output_too_large")
            val body=bytes.toString(Charsets.UTF_8)
            if(t.isLog) JSONObject().put("content",body) else {
                val row=JSONObject(body)
                if(row.optLong("number")!=t.number || !row.has("title")) return err("github_invalid_response")
                GitHubWriteTools.project(GitHubWriteTools.Operation("pr-create",t.repo,"GET",route,JSONObject(),200),row)
            }
        } catch(_:Oversize){err("github_output_too_large")}
          catch(_:IOException){err("github_network_error")}
          catch(_:org.json.JSONException){err("github_invalid_response")}
    }
    internal class Oversize:IOException()
    internal fun fixedRead(path:String,media:String,token:String?):Wire {
        val req=Request.Builder().url("https://api.github.com$path")
            .header("Accept",media).header("X-GitHub-Api-Version","2022-11-28")
        token?.let { req.header("Authorization","Bearer $it") }
        return send(req.build())
    }
    private fun send(req:Request):Wire=http.newCall(req).execute().use { res ->
        if(res.code!=200) return@use Wire(res.code,res.header("Location"))
        val body=res.body ?: return@use Wire(res.code)
        val source=body.source()
        if(body.contentLength()>MAX||source.request(MAX+1)) throw Oversize()
        Wire(res.code,bytes=source.readByteArray())
    }
    internal fun resolveRead(public: JSONObject, owner: (() -> JSONObject)?): JSONObject {
        if (owner == null || public.optString("stage") == "log_download" ||
            public.optInt("http_status", 0) !in setOf(401, 403, 404)) return public
        val fallback = owner()
        if (fallback.optString("error") != "github_no_matching_current_enrollment") return fallback
        // Keep the anonymous provider status as well as the missing enrollment reason.
        return JSONObject(public.toString()).put("owner_error", "github_no_matching_current_enrollment")
    }

    fun err(s:String)=JSONObject().put("error",s)
}
