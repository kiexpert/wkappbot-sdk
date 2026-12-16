package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class GitHubCoreReadsTest {
 @Test fun logRedirectNeverForwardsCredential() {
   val target=GitHubCoreReads.Target(true,"a/b",153248349704L)
   var n=0
   val out=GitHubCoreReads.call(target,"test-secret") {
     n++
     if(n==1){ assertEquals("Bearer test-secret",it.header("Authorization")); assertEquals("/repos/a/b/actions/jobs/153248349704/logs",it.url.encodedPath)
       GitHubCoreReads.Wire(302,"https://testabc001.blob.core.windows.net/logs?sig=fake")
     } else { assertNull(it.header("Authorization")); assertNull(it.header("Referer")); GitHubCoreReads.Wire(200,bytes="테스트 로그".toByteArray()) }
   }
   assertEquals(2,n); assertEquals("테스트 로그",out.getString("content"))
 }
 @Test fun rejectUnexpectedRedirectAndNeverFollowSecondHop() {
   val target=GitHubCoreReads.Target(true,"a/b",7)
   var n=0
   assertEquals("github_log_redirect_refused",GitHubCoreReads.call(target) { n++;GitHubCoreReads.Wire(302,"https://actions.githubusercontent.com.evil.example/file") }.getString("error"))
   assertEquals(1,n)
   n=0
   assertEquals("github_redirect_refused",GitHubCoreReads.call(target) { n++;GitHubCoreReads.Wire(302,"https://actions.githubusercontent.com/file") }.getString("error"))
   assertEquals(2,n)
 }
 @Test fun prMatchesExactNumberAndDropsNestedCloneCredential() {
   val args=GitHubCoreReads.argv(GitHubCoreReads.PR,JSONObject().put("repository_full_name","a/b").put("pr_number",7))!!
   val t=GitHubCoreReads.parse(args)!!
   val body="""{"number":7,"title":"Add test","head":{"ref":"feature","sha":"head","repo":{"full_name":"a/b","temp_clone_token":"secret"}}}"""
   val out=GitHubCoreReads.call(t) { GitHubCoreReads.Wire(200,bytes=body.toByteArray()) }
   assertEquals("feature",out.getString("head"));assertFalse(out.toString().contains("secret"))
   assertEquals("github_invalid_response",GitHubCoreReads.call(t.copy(number=8)) { GitHubCoreReads.Wire(200,bytes=body.toByteArray()) }.getString("error"))
 }
 @Test fun jobInputMustBeTypedAndRepositoryScoped() {
   assertNull(GitHubCoreReads.argv(GitHubCoreReads.LOGS, JSONObject().put("repo_full_name","a/b").put("job_id","5")))
   assertNull(GitHubCoreReads.parse(listOf("git","actions","logs","a/..","5")))
 }
}
