package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class GitHubExtraReadsTest {
 @Test fun everySchemaRoutes() {
  assertEquals(7,GitHubExtraReads.schemas().size)
  for ((name,s) in GitHubExtraReads.specs) {
   val argv=GitHubExtraReads.argv(name,JSONObject().put("repo_full_name","owner/repo")
      .put(s.id,if(s.id=="commit_sha") "abcdef123" else 49255600000L))!!
   assertTrue(GitHubExtraReads.path(argv)!!.startsWith("/repos/owner/repo/"))
  }
 }
 @Test fun commentsReviewsAndFileProjection() {
  val p=listOf("git","pr","comments","owner/repo","42")
  val obj=GitHubExtraReads.call(p) { path ->
   assertEquals("/repos/owner/repo/issues/42/comments?per_page=100&page=1",path)
   200 to JSONObject("""{"_items":[{"id":1,"body":"hello"}]}""")
  }
  assertEquals("hello",obj.getJSONArray("comments").getJSONObject(0).getString("body"))
  assertEquals("https://github.com/owner/repo/pull/42",obj.getString("display_url"))
  val files=GitHubExtraReads.call(listOf("git","pr","files","owner/repo","42")){
   200 to JSONObject("""{"_items":[{"filename":"src/example.kt"}]}""")
  }
  assertEquals("src/example.kt",files.getJSONArray("filenames").getString(0))
 }
 @Test fun artifactNameEncodedAndResponseUnchanged() {
  val argv=GitHubExtraReads.argv("github_fetch_workflow_run_artifacts",JSONObject()
      .put("repo_full_name","a/b").put("run_id",123).put("name","Build + 2"))!!
  val out=GitHubExtraReads.call(argv) {
   assertEquals("/repos/a/b/actions/runs/123/artifacts?name=Build+%2B+2&per_page=100&page=1",it)
   200 to JSONObject("""{"artifacts":[{"name":"Build + 2"}]}""")
  }
  assertEquals("Build + 2",out.getJSONArray("artifacts").getJSONObject(0).getString("name"))
 }
 @Test fun providerFailuresAndBadArgDoNotLookSuccessful() {
  val a=listOf("git","actions","steps","a/b","12")
  assertEquals("github_not_found_or_private",GitHubExtraReads.call(a){404 to null}.getString("error"))
  assertEquals("github_invalid_response",GitHubExtraReads.call(a){200 to JSONObject()}.getString("error"))
  assertEquals("invalid_arguments",GitHubExtraReads.call(a+"extra"){error("should not call provider")}.getString("error"))
 }
}
