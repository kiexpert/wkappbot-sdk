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
 @Test fun missingOwnerEnrollmentPreservesAnonymousStatusWithoutChangingInput() {
   val public = GitHubCoreReads.err("github_access_denied").put("http_status", 403)
   val out = GitHubCoreReads.resolveRead(public) { GitHubCoreReads.err("github_no_matching_current_enrollment") }
   assertEquals(403, out.getInt("http_status"))
   assertEquals("github_access_denied", out.getString("error"))
   assertEquals("github_no_matching_current_enrollment", out.getString("owner_error"))
   assertFalse(public.has("owner_error"))
 }
 @Test fun successfulAndNonAuthPublicResponsesNeverUseOwnerAuthorization() {
   val output = JSONObject().put("content", "public log")
   val expired = GitHubCoreReads.err("github_job_logs_expired").put("http_status", 410)
   assertSame(output, GitHubCoreReads.resolveRead(output) { error("unexpected fallback") })
   assertSame(expired, GitHubCoreReads.resolveRead(expired) { error("unexpected fallback") })
 }
 @Test fun publicAuthErrorsUseOnlyAnAvailableOwnerRead() {
   val denied = GitHubCoreReads.err("github_not_found_or_private").put("http_status", 404)
   assertSame(denied, GitHubCoreReads.resolveRead(denied, null))
   val enrolled = JSONObject().put("content", "authorized log")
   assertSame(enrolled, GitHubCoreReads.resolveRead(denied) { enrolled })
 }
 @Test fun approvedLogRedirectFailureNeverRetriesWithOwnerAuthorization() {
   var calls = 0
   val result = GitHubCoreReads.call(GitHubCoreReads.Target(true, "a/b", 7)) {
     if (calls++ == 0) GitHubCoreReads.Wire(302, "https://actions.githubusercontent.com/file")
     else {
       assertNull(it.header("Authorization"))
       GitHubCoreReads.Wire(404)
     }
   }
   assertEquals(404, result.getInt("http_status"))
   assertEquals("log_download", result.getString("stage"))
   assertSame(result, GitHubCoreReads.resolveRead(result) { error("unexpected credential retry") })
   assertEquals(2, calls)
 }
 @Test fun jobInputMustBeTypedAndRepositoryScoped() {
   assertNull(GitHubCoreReads.argv(GitHubCoreReads.LOGS, JSONObject().put("repo_full_name","a/b").put("job_id","5")))
   assertNull(GitHubCoreReads.parse(listOf("git","actions","logs","a/..","5")))
 }
}
