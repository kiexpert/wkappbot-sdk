package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class GitHubWriteToolsTest {
 private val repo="a/b"
 private fun parse(name:String,json:String):GitHubWriteTools.Operation? =
  GitHubWriteTools.argv("github_"+name,JSONObject(json))?.let(GitHubWriteTools::parse)
 @Test fun pullRequestAliasesAndSecretFreeResult() {
  val op=parse("create_pull_request","""{"repository_full_name":"$repo","head_branch":"x","base":"main","draft":true,"title":"Go"}""")!!
  assertEquals("/repos/a/b/pulls",op.route);assertEquals("x",op.body.getString("head"));assertTrue(op.body.getBoolean("draft"))
  val r=GitHubWriteTools.project(op,JSONObject("""{"number":2,"title":"Go","head":{"ref":"x","repo":{"full_name":"a/b","temp_clone_token":"fake"}}}"""))
  assertFalse(r.toString().contains("temp_clone_token"));assertEquals("a/b",r.getString("head_repo_full_name"))
  assertNull(parse("create_pull_request","""{"repository_full_name":"$repo","head":"x","head_branch":"y","base":"main","title":"Go"}"""))
 }
 @Test fun issueAndCommentRoutes() {
  val i=parse("create_issue","""{"repository_full_name":"$repo","title":"Issue","labels":["one"],"milestone":3}""")!!
  assertEquals(201,i.expected);assertEquals("one",i.body.getJSONArray("labels").getString(0))
  val c=parse("add_comment_to_issue","""{"repo_full_name":"$repo","pr_number":42,"comment":"hello"}""")!!
  assertEquals("/repos/a/b/issues/42/comments",c.route);assertEquals("hello",c.body.getString("body"))
 }
 @Test fun mergePreservesRequiredHeadAndRejectsUnexpectedOutcome() {
  val sha="a".repeat(40)
  val op=parse("merge_pull_request","""{"repository_full_name":"$repo","pr_number":42,"expected_head_sha":"$sha","merge_method":"squash"}""")!!
  assertEquals("PUT",op.method);assertEquals(sha,op.body.getString("sha"))
  assertFalse(GitHubWriteTools.project(op,JSONObject("""{"merged":false}""")).getBoolean("merged"))
 }
 @Test fun rerunEndpointsAndArgumentValidation() {
  assertEquals("/repos/a/b/actions/runs/4294967296/rerun-failed-jobs",parse("rerun_failed_workflow_run_jobs","""{"repo_full_name":"$repo","run_id":4294967296}""")!!.route)
  assertEquals("/repos/a/b/actions/jobs/123/rerun",parse("rerun_workflow_job","""{"repo_full_name":"$repo","job_id":123}""")!!.route)
  assertNull(parse("rerun_workflow_job","""{"repo_full_name":"$repo","job_id":"123"}"""))
  assertNull(parse("rerun_workflow_job","""{"repo_full_name":"$repo","job_id":123,"token":"fake"}"""))
 }
}
