package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class GitHubReviewWriteTest {
  private fun op(name:String,s:String)=GitHubWriteTools.argv("github_"+name,JSONObject(s))?.let(GitHubWriteTools::parse)
  @Test fun reviewKeepsInlineLocations() {
    val v=op("add_review_to_pr","""{"repo_full_name":"a/b","pr_number":7,"action":"REQUEST_CHANGES","review":"Please revise","file_comments":[{"path":"a.kt","body":"Issue","line":5,"side":"RIGHT","start_line":3,"start_side":"RIGHT"}]}""")!!
    assertEquals("/repos/a/b/pulls/7/reviews",v.route)
    assertEquals("REQUEST_CHANGES",v.body.getString("event"))
    assertEquals(3,v.body.getJSONArray("comments").getJSONObject(0).getInt("start_line"))
    assertEquals(13,GitHubWriteTools.project(v,JSONObject("""{"id":13}""")).getInt("review_id"))
  }
  @Test fun rejectInvalidOrIncompleteReview() {
    assertNull(op("add_review_to_pr","""{"repo_full_name":"a/b","pr_number":7,"action":"COMMENT"}"""))
    assertNull(op("add_review_to_pr","""{"repo_full_name":"a/b","pr_number":7,"action":"APPROVE","file_comments":[{"path":"a.kt","body":"Issue","line":"5"}]}"""))
  }
  @Test fun statusAndBaseMapExactly() {
    val p=op("update_pull_request","""{"repository_full_name":"a/b","pr_number":2,"base_branch":"stable","state":"closed"}""")!!
    assertEquals("/repos/a/b/pulls/2",p.route);assertEquals("stable",p.body.getString("base"));assertEquals("PATCH",p.method)
    val i=op("update_issue","""{"repository_full_name":"a/b","issue_number":3,"state":"closed","state_reason":"not_planned","labels":[]}""")!!
    assertEquals("/repos/a/b/issues/3",i.route);assertEquals(0,i.body.getJSONArray("labels").length())
    assertNull(op("update_issue","""{"repository_full_name":"a/b","issue_number":3,"state_reason":"not_planned"}"""))
  }
  @Test fun labelAddsRatherThanReplaces() {
    val l=op("label_pr","""{"repository_full_name":"a/b","pr_number":4,"label":"triage"}""")!!
    assertEquals("POST",l.method);assertEquals("/repos/a/b/issues/4/labels",l.route)
    assertEquals("triage",l.body.getJSONArray("labels").getString(0))
  }
}
