package kr.kivilab.appbot
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class GitHubPrPatchesTest {
 private fun meta(count:Int,rev:String="a")=JSONObject().put("number",7).put("changed_files",count)
    .put("head",JSONObject().put("sha",rev.repeat(40))).put("base",JSONObject().put("sha","b".repeat(40)))
 private fun wire(x:Any)=GitHubCoreReads.Wire(200,bytes=x.toString().toByteArray())
 private fun q(verb:String,opt:String?=null)=GitHubPrPatches.Query(verb,"a/b",7,opt)
 @Test fun rawDiffAndPatchMediaStayDistinct() {
    for (mode in listOf("diff","patch")) {
        assertEquals("raw $mode",GitHubPrPatches.call(q("diff",mode)) { path,media->
            assertEquals("/repos/a/b/pulls/7",path); assertEquals("application/vnd.github.$mode",media);wire("raw $mode")
        }.getString("diff"))
    }
 }
 @Test fun paginatesPast100FilesWithoutTruncation() {
    val paths=ArrayList<String>()
    val out=GitHubPrPatches.call(q("patches")){ path,_->
        paths.add(path)
        if(!path.contains("/files")) wire(meta(101))
        else wire(JSONArray((if(path.endsWith("page=1")) (0..99) else (100..100)).map { JSONObject().put("filename","file$it.kt").put("patch","+x") }))
    }
    assertEquals(101,out.getJSONArray("patches").length())
    assertTrue(paths.any{it.endsWith("page=2")})
    assertEquals(paths.first(),paths.last())
 }
 @Test fun preservesExactFilePathAndDistinguishesMissingPatch() {
    val actual="folder/file x.kt"
    val files=JSONArray().put(JSONObject().put("filename",actual))
    fun out(path:String)=GitHubPrPatches.call(q("file-patch",path)){p,_->wire(if(p.contains("/files")) files else meta(1))}
    assertEquals(actual,out(actual).getJSONObject("patch").getString("filename"))
    assertTrue(out(actual).getJSONObject("patch").isNull("patch"))
    assertTrue(out("folder/file x").isNull("patch"))
 }
 @Test fun changedHeadAndBrokenPageNeverReturnPartialSuccess() {
    var reads=0
    val changed=GitHubPrPatches.call(q("patches")){_,_->wire(meta(0,if(reads++==0)"a" else "c"))}
    assertEquals("github_patch_revision_changed",changed.getString("error"))
    val missing=GitHubPrPatches.call(q("patches")){path,_->wire(if(path.contains("/files")) JSONArray() else meta(1))}
    assertEquals("github_patch_file_list_changed",missing.getString("error"))
 }
 @Test fun invalidInputsNeverProduceRoute() {
    assertNull(GitHubPrPatches.argv("github_get_pr_diff",JSONObject().put("repo_full_name","a/b").put("pr_number",7).put("format","other")))
    assertNull(GitHubPrPatches.argv("github_fetch_pr_file_patch",JSONObject().put("repo_full_name","a/b").put("pr_number",7)))
 }
}
