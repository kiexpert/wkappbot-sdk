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
 @Test fun assigneesLockReactionsAndReviewCommentUpdate() {
  val add=parse("add_issue_assignees","""{"repository_full_name":"$repo","issue_number":12,"assignees":["alice","bob"]}""")!!
  assertEquals("POST",add.method);assertEquals("/repos/a/b/issues/12/assignees",add.route);assertEquals(201,add.expected)
  assertEquals(2,add.body.getJSONArray("assignees").length())
  assertNull(parse("add_issue_assignees","""{"repository_full_name":"$repo","issue_number":12,"assignees":[]}"""))
  assertNull(parse("add_issue_assignees","""{"repository_full_name":"$repo","issue_number":12,"assignees":["bad name"]}"""))
  val rm=parse("remove_issue_assignees","""{"repository_full_name":"$repo","issue_number":12,"assignees":["alice"]}""")!!
  assertEquals("DELETE",rm.method);assertEquals(200,rm.expected)
  val lock=parse("lock_issue_conversation","""{"repository_full_name":"$repo","issue_number":12,"lock_reason":"resolved"}""")!!
  assertEquals("PUT",lock.method);assertEquals(204,lock.expected);assertEquals("resolved",lock.body.getString("lock_reason"))
  assertNull(parse("lock_issue_conversation","""{"repository_full_name":"$repo","issue_number":12,"lock_reason":"because"}"""))
  val unlock=parse("unlock_issue_conversation","""{"repository_full_name":"$repo","issue_number":12}""")!!
  assertEquals("DELETE",unlock.method);assertEquals("/repos/a/b/issues/12/lock",unlock.route);assertEquals(204,unlock.expected)
  val rc=parse("update_review_comment","""{"repo_full_name":"$repo","comment_id":77,"comment":"fixed"}""")!!
  assertEquals("PATCH",rc.method);assertEquals("/repos/a/b/pulls/comments/77",rc.route);assertEquals(200,rc.expected)
  assertNull(parse("update_review_comment","""{"repo_full_name":"$repo","comment_id":77,"comment":" "}"""))
  val react=parse("add_reaction_to_issue_comment","""{"repo_full_name":"$repo","comment_id":55,"reaction":"heart"}""")!!
  assertEquals("POST",react.method);assertEquals("/repos/a/b/issues/comments/55/reactions",react.route);assertEquals(201,react.expected)
  assertEquals("heart",react.body.getString("content"))
  assertNull(parse("add_reaction_to_issue_comment","""{"repo_full_name":"$repo","comment_id":55,"reaction":"love"}"""))
  val pr=parse("add_reaction_to_pr","""{"repo_full_name":"$repo","pr_number":7,"reaction":"+1"}""")!!
  assertEquals("/repos/a/b/issues/7/reactions",pr.route);assertEquals("+1",pr.body.getString("content"))
  val rrc=parse("add_reaction_to_pr_review_comment","""{"repo_full_name":"$repo","comment_id":9,"reaction":"rocket"}""")!!
  assertEquals("/repos/a/b/pulls/comments/9/reactions",rrc.route)
  val dr=parse("remove_reaction_from_pr","""{"repo_full_name":"$repo","pr_number":7,"reaction_id":999}""")!!
  assertEquals("DELETE",dr.method);assertEquals("/repos/a/b/issues/7/reactions/999",dr.route);assertEquals(204,dr.expected)
  assertEquals("/repos/a/b/issues/comments/55/reactions/999",
   parse("remove_reaction_from_issue_comment","""{"repo_full_name":"$repo","comment_id":55,"reaction_id":999}""")!!.route)
  assertEquals("/repos/a/b/pulls/comments/9/reactions/999",
   parse("remove_reaction_from_pr_review_comment","""{"repo_full_name":"$repo","comment_id":9,"reaction_id":999}""")!!.route)
  val done=GitHubWriteTools.project(react,JSONObject("""{"id":321,"content":"heart"}"""))
  assertTrue(done.getBoolean("success"));assertEquals(321L,done.getLong("reaction_id"));assertEquals("heart",done.getString("content"))
  val upd=GitHubWriteTools.project(rc,JSONObject("""{"id":77,"html_url":"https://github.com/a/b/pull/1#discussion_r77"}"""))
  assertTrue(upd.getBoolean("success"));assertEquals(77L,upd.getLong("id"))
  assertEquals("https://github.com/a/b/pull/1#discussion_r77",upd.getString("url"))
 }
}
