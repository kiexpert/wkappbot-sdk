package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** GitHub PR-scoped diffs, not local git diff. Never fetches URLs supplied by users. */
internal object GitHubPrPatches {
    private const val DIFF="github_get_pr_diff"
    private const val PATCHES="github_fetch_pr_patch"
    private const val FILE="github_fetch_pr_file_patch"
    private const val JSON="application/vnd.github+json"
    private const val LIMIT=4*1024*1024
    val names=setOf(DIFF,PATCHES,FILE)
    private val verbs=mapOf(DIFF to "diff",PATCHES to "patches",FILE to "file-patch")
    private val repo=Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val id=Regex("[1-9][0-9]{0,18}")
    private val sha=Regex("[a-fA-F0-9]{40}")
    data class Query(val verb:String,val repo:String,val number:Long,val opt:String?)
    fun schemas()=names.map { n ->
        val props=JSONObject().put("repo_full_name",type("string")).put("pr_number",type("integer"))
        val required=mutableListOf("repo_full_name","pr_number")
        if(n==DIFF) props.put("format",type("string").put("enum",JSONArray(listOf("diff","patch"))))
        if(n==FILE){props.put("path",type("string"));required.add("path")}
        JSONObject().put("name",n).put("description","Read PR diff or changed-file patches from GitHub.com.")
            .put("annotations",JSONObject().put("readOnlyHint",true).put("destructiveHint",false).put("openWorldHint",true))
            .put("inputSchema",JSONObject().put("type","object").put("properties",props)
                .put("required",JSONArray(required)).put("additionalProperties",false))
    }
    private fun type(t:String)=JSONObject().put("type",t)
    fun argv(n:String,a:JSONObject):List<String>? {
        val verb=verbs[n] ?: return null
        val k=if(n==DIFF) "format" else if(n==FILE) "path" else null
        if(a.keys().asSequence().any{it!="repo_full_name" && it!="pr_number" && it!=k}) return null
        val r=a.opt("repo_full_name") as? String ?: return null
        val p=when(val v=a.opt("pr_number")){is Int,is Long->v.toString();else->return null}
        val cmd=listOf("git","pr",verb,r,p)
        if(k==null || n==DIFF && !a.has(k)) return cmd.takeIf{parse(it)!=null}
        return (cmd+listOf("--$k",a.opt(k) as? String ?: return null)).takeIf{parse(it)!=null}
    }
    fun owns(a:List<String>)=a.take(2)==listOf("git","pr") && a.getOrNull(2) in verbs.values
    fun parse(a:List<String>):Query? {
        if(!owns(a) || a.size !in setOf(5,7) || !repo.matches(a[3]) ||
            a[3].substringAfter('/') in setOf(".","..") || !id.matches(a[4])) return null
        val num=a[4].toLongOrNull() ?: return null
        val opt=when(a[2]){
            "diff" -> if(a.size==5) "diff" else a[6].takeIf{a[5]=="--format" && it in setOf("diff","patch")} ?: return null
            "file-patch" -> if(a.size==7 && a[5]=="--path" && a[6].length in 1..4096 && '\u0000' !in a[6]) a[6] else return null
            else -> if(a.size==5) null else return null
        }
        return Query(a[2],a[3],num,opt)
    }
    fun call(q:Query,token:String?=null,fetch:(String,String)->GitHubCoreReads.Wire={ p,m ->
        GitHubCoreReads.fixedRead(p,m,token)
    }):JSONObject {
        val base="/repos/${q.repo}/pulls/${q.number}"
        val started=System.nanoTime()
        fun request(path:String,media:String=JSON):String {
            if((System.nanoTime()-started)/1_000_000 > 15_000) throw Rejected("github_pr_patch_deadline")
            val w=fetch(path,media)
            if(w.status!=200) throw Rejected(when(w.status){
                401,403 -> "github_access_denied"
                404 -> "github_not_found_or_private"
                406 -> "github_diff_unavailable"
                429 -> "github_rate_limited"
                in 300..399 -> "github_redirect_refused"
                else -> "github_http_error"
            },w.status)
            val b=w.bytes ?: throw Rejected("github_invalid_response")
            if(b.size>LIMIT) throw Rejected("github_output_too_large")
            return b.toString(Charsets.UTF_8)
        }
        return try {
            if(q.verb=="diff") return JSONObject().put("diff",request(base,"application/vnd.github.${q.opt}"))
            fun meta()=JSONObject(request(base)).also {
                if(it.optLong("number")!=q.number) throw Rejected("github_invalid_response")
            }
            fun fingerprint(m:JSONObject):String {
                val head=m.optJSONObject("head")?.optString("sha").orEmpty()
                val baseSha=m.optJSONObject("base")?.optString("sha").orEmpty()
                if (!sha.matches(head) || !sha.matches(baseSha)) throw Rejected("github_invalid_response")
                return "$head:$baseSha:${m.optInt("changed_files",-1)}"
            }
            val m=meta()
            val rev=fingerprint(m)
            val count=m.optInt("changed_files",-1)
            if(count !in 0..3000) throw Rejected("github_patch_file_limit_or_unknown_count")
            val out=JSONArray()
            val seen=mutableSetOf<String>()
            var match:JSONObject?=null
            var bytes=0
            pages@for(page in 1..((count+99)/100)){
                val files=JSONArray(request("$base/files?per_page=100&page=$page"))
                if(files.length()!=minOf(100,count-(page-1)*100)) throw Rejected("github_patch_file_list_changed")
                for(i in 0 until files.length()){
                    val row=files.optJSONObject(i) ?: throw Rejected("github_invalid_response")
                    val name=row.opt("filename") as? String ?: throw Rejected("github_invalid_response")
                    if(!seen.add(name)) throw Rejected("github_patch_file_list_changed")
                    if(q.verb=="file-patch" && name!=q.opt) continue
                    val item=JSONObject().put("filename",name).put("patch",row.opt("patch") as? String ?: JSONObject.NULL)
                    if(q.verb=="file-patch"){match=item;break@pages}
                    bytes+=item.toString().toByteArray(Charsets.UTF_8).size
                    if(bytes>LIMIT) throw Rejected("github_output_too_large")
                    out.put(item)
                }
            }
            if(fingerprint(meta())!=rev) throw Rejected("github_patch_revision_changed")
            if(q.verb=="file-patch") JSONObject().put("patch",match ?: JSONObject.NULL) else {
                val title=m.optString("title")
                val url=m.optString("html_url")
                JSONObject().put("patches",out).put("total_count",count).put("returned_count",out.length()).put("truncated",false).put("display_title",title).put("display_url",url).put("title",title).put("url",url)
            }
        } catch(e:Rejected) { err(e.message.orEmpty()).also { if(e.status!=null) it.put("http_status",e.status) } }
          catch(_:GitHubCoreReads.Oversize){err("github_output_too_large")}
          catch(_:IOException){err("github_network_error")}
          catch(_:org.json.JSONException){err("github_invalid_response")}
    }
    private class Rejected(reason:String,val status:Int?=null):Exception(reason)
    private fun err(reason:String)=JSONObject().put("error",reason)
}
