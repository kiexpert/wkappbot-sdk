package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class GitHubReviewLifecycleTest {
    private val repo="owner/project"
    private fun q(v:String)=GitHubReviewLifecycle.Query(v,repo,27)
    private fun row(draft:Boolean,r:String=repo)=JSONObject("""{"node_id":"PR_test27","number":27,"title":"Test","state":"open","draft":$draft,"base":{"repo":{"full_name":"$r","temp_clone_token":"hidden"}}}""")
    private fun wire(v:JSONObject)=GitHubCoreReads.Wire(200,bytes=v.toString().toByteArray())
    @Test fun verifiesMutationAndReadsBackBothDirections() {
        for((v,draft) in listOf("draft" to true,"ready" to false)){
            var calls=0
            val op=if(draft) "convertPullRequestToDraft" else "markPullRequestReadyForReview"
            val out=GitHubReviewLifecycle.run(q(v),{path->
                assertEquals("/repos/$repo/pulls/27",path);wire(row(if(calls++==0) !draft else draft))
            },{body->
                assertTrue(body.getString("query").contains(op))
                assertFalse(body.getString("query").contains("PR_test27"))
                assertEquals("PR_test27",body.getJSONObject("variables").getJSONObject("input").getString("pullRequestId"))
                wire(JSONObject("""{"data":{"$op":{"pullRequest":{"id":"PR_test27","number":27,"isDraft":$draft}}}}"""))
            })
            assertEquals(2,calls);assertEquals(draft,out.getBoolean("draft"));assertFalse(out.toString().contains("hidden"))
        }
    }
    @Test fun preventsWriteOnWrongRepositoryAndAlreadySatisfiedState() {
        val wrong=GitHubReviewLifecycle.run(q("draft"),{wire(row(false,"other/project"))},{error("must not mutate")})
        assertEquals("github_pr_identity_mismatch",wrong.getString("error"))
        val done=GitHubReviewLifecycle.run(q("draft"),{wire(row(true))},{error("must not mutate")})
        assertTrue(done.getBoolean("draft"))
    }
    @Test fun http200WithGraphqlErrorsIsNotSuccess() {
        val out=GitHubReviewLifecycle.run(q("draft"),{wire(row(false))},{wire(JSONObject("""{"errors":[{"message":"denied"}]}"""))})
        assertEquals("github_graphql_operation_unconfirmed",out.getString("error"))
    }
    @Test fun doesNotRetryAmbiguousWriteAndRejectsStaleReadback() {
        var calls=0
        val out=GitHubReviewLifecycle.run(q("draft"),{wire(row(false))},{calls++;throw java.io.IOException()})
        assertEquals(1,calls);assertEquals("github_write_outcome_unknown_verify_before_retry",out.getString("error"))
        val stale=GitHubReviewLifecycle.run(q("draft"),{wire(row(false))},
           {wire(JSONObject("""{"data":{"convertPullRequestToDraft":{"pullRequest":{"id":"PR_test27","number":27,"isDraft":true}}}}"""))})
        assertEquals("github_pr_state_unconfirmed",stale.getString("error"))
    }
}
