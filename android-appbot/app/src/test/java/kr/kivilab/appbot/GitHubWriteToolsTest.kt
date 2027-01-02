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
 @Test fun issueLabelsCommentEditAndReviewReplyRoutes() {
  val add=parse("add_issue_labels","""{"repository_full_name":"$repo","issue_number":12,"labels":["bug","help wanted"]}""")!!
  assertEquals("POST",add.method);assertEquals("/repos/a/b/issues/12/labels",add.route);assertEquals(200,add.expected)
  assertEquals(2,add.body.getJSONArray("labels").length())
  assertNull(parse("add_issue_labels","""{"repository_full_name":"$repo","issue_number":12,"labels":[]}"""))
  assertNull(parse("add_issue_labels","""{"repository_full_name":"$repo","issue_number":12,"labels":[" "]}"""))
  val remove=parse("remove_issue_label","""{"repository_full_name":"$repo","issue_number":12,"label":"c++ help/wanted"}""")!!
  assertEquals("DELETE",remove.method);assertEquals("/repos/a/b/issues/12/labels/c%2B%2B%20help%2Fwanted",remove.route);assertEquals(200,remove.expected)
  assertNull(parse("remove_issue_label","""{"repository_full_name":"$repo","issue_number":12,"label":" "}"""))
  val edit=parse("update_issue_comment","""{"repo_full_name":"$repo","comment_id":55,"comment":"fixed"}""")!!
  assertEquals("PATCH",edit.method);assertEquals("/repos/a/b/issues/comments/55",edit.route);assertEquals("fixed",edit.body.getString("body"))
  assertNull(parse("update_issue_comment","""{"repo_full_name":"$repo","comment_id":55,"comment":" "}"""))
  val reply=parse("reply_to_review_comment","""{"repo_full_name":"$repo","pr_number":7,"comment_id":99,"comment":"done"}""")!!
  assertEquals("POST",reply.method);assertEquals("/repos/a/b/pulls/7/comments/99/replies",reply.route);assertEquals(201,reply.expected)
  assertEquals("done",reply.body.getString("body"))
  assertNull(parse("reply_to_review_comment","""{"repo_full_name":"$repo","pr_number":7,"comment_id":"99","comment":"done"}"""))
  val replied=GitHubWriteTools.project(reply,JSONObject("""{"id":123,"html_url":"https://github.com/a/b/pull/7#discussion_r123"}"""))
  assertEquals(123L,replied.getLong("id"));assertTrue(replied.getBoolean("success"))
  assertEquals("https://github.com/a/b/pull/7#discussion_r123",replied.getString("url"))
  val edited=GitHubWriteTools.project(edit,JSONObject("""{"id":55}"""))
  assertTrue(edited.getBoolean("success"));assertEquals(55L,edited.getLong("id"))
 }
}
