package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PublicSdkActionsTest {
    @Test fun anyPublicGitHubRepoCanBeQueriedWithoutAddingAnotherHost() {
        for (repository in listOf("kiexpert/wkappbot-sdk", "octocat/Hello-World", "OWNER/.github")) {
            assertEquals(repository.lowercase(),
                PublicSdkActions.parse(listOf("git", "actions", "status", repository, "42"))?.repository)
        }
        for (value in listOf("https://evil.invalid/a", "github.com/a/b", "owner/..", "owner/.",
            "owner/repo?token=x", "owner/repo%2F..", "owner/a#b", "owner/repo.git/extra")) {
            assertNull(value, PublicSdkActions.parse(listOf("git", "actions", "status", value, "42")))
        }
    }

    @Test fun statusUsesRequestedRepoAndRejectsMismatchedResponse() {
        val expected = "a".repeat(40)
        val query = PublicSdkActions.parse(listOf("git", "actions", "status", "other/project", "42", "--expect-sha", expected))!!
        fun response(repository: String) = PublicSdkActions.evaluate(query, { repo, id ->
            assertEquals("other/project", repo)
            assertEquals(42L, id)
            200 to JSONObject().put("id", id).put("run_attempt", 1).put("head_sha", expected)
                .put("status", "completed").put("conclusion", "success")
                .put("repository", JSONObject().put("full_name", repository))
        }, { 0L }, { error("status cannot wait") })
        assertEquals("https://github.com/other/project/actions/runs/42", response("Other/Project").getString("url"))
        assertEquals("actions_repository_mismatch", response("owner/different").getString("error"))
    }
}
