package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class GitHubPendingTest {
 @Test fun placeholdersNeverReportSuccessOrClaimNativeGit() {
  assertEquals(14,GitHubPendingTools.names.size)
  for (name in listOf("github_add_issue_labels", "github_remove_issue_label", "github_update_issue_comment", "github_reply_to_review_comment",
      "github_update_review_comment", "github_add_issue_assignees", "github_remove_issue_assignees",
      "github_lock_issue_conversation", "github_unlock_issue_conversation",
      "github_add_reaction_to_issue_comment", "github_add_reaction_to_pr", "github_add_reaction_to_pr_review_comment",
      "github_remove_reaction_from_issue_comment", "github_remove_reaction_from_pr", "github_remove_reaction_from_pr_review_comment")) {
   assertTrue(name, name in GitHubWriteTools.names)
   assertFalse(name, name in GitHubPendingTools.names)
  }
  for (name in listOf("github_list_releases", "github_get_release")) {
   assertTrue(name, name in GitHubReleaseReads.names)
   assertFalse(name, name in GitHubPendingTools.names)
  }
  assertFalse(GitHubPrSearch.NAME in GitHubPendingTools.names)
  for (name in GitHubPendingTools.names) {
   assertTrue(GitHubPendingTools.owns(GitHubPendingTools.argv(name)))
   assertFalse(GitHubPendingTools.error(name).getBoolean("ok"))
   assertEquals("not_implemented",GitHubPendingTools.error(name).getString("error"))
  }
  assertFalse(GitHubPendingTools.owns(GitHubPendingTools.argv("github_create_branch")))
  assertTrue(GitHubPendingTools.names.intersect(GitHubWriteTools.names).isEmpty())
  assertTrue(GitHubPendingTools.names.intersect(GitHubReadTools.names).isEmpty())
  assertTrue(GitHubPendingTools.names.intersect(GitHubExtraReads.specs.keys).isEmpty())
  assertTrue(GitHubPendingTools.names.intersect(GitHubPublicReads.names).isEmpty())
  assertTrue(GitHubPendingTools.names.intersect(GitHubAccountReads.names).isEmpty())
  assertTrue(GitHubPendingTools.names.intersect(GitHubReleaseReads.names).isEmpty())
  for(name in GitHubPublicReads.names) assertFalse(name in GitHubPendingTools.names)
  for(name in GitHubAccountReads.names) assertFalse(name in GitHubPendingTools.names)
 }
 @Test fun reviewerWritesKeepProviderMethodsAndOptions() {
  fun parse(name:String,json:String)=GitHubWriteTools.argv("github_"+name,JSONObject(json))?.let(GitHubWriteTools::parse)
  val a=parse("request_pull_request_reviewers","""{"repository_full_name":"a/b","pr_number":12,"reviewers":["alice","bob"]}""")!!
  val b=parse("remove_pull_request_reviewers","""{"repository_full_name":"a/b","pr_number":12,"team_reviewers":["team"]}""")!!
  assertEquals("/repos/a/b/pulls/12/requested_reviewers",a.route)
  assertEquals("POST",a.method);assertEquals(201,a.expected)
  assertEquals("DELETE",b.method);assertEquals(200,b.expected)
  assertEquals(0,b.body.getJSONArray("reviewers").length())
  assertEquals("team",b.body.getJSONArray("team_reviewers").getString(0))
  assertNull(parse("request_pull_request_reviewers","""{"repository_full_name":"a/b","pr_number":12,"reviewers":[]}"""))
 }
}
