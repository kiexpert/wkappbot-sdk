package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubPrSearchTest {
    private val cmd = listOf("git", "pr", "search", "owner/repo", "fix app")
    private val row = """{"number":42,"title":"Fix","pull_request":{},"repository_url":"https://api.github.com/repos/owner/repo","html_url":"https://github.com/owner/repo/pull/42"}"""
    @Test fun implementsPreviouslyPendingName() {
        assertTrue(GitHubPrSearch.owns(cmd))
        assertFalse(GitHubPrSearch.NAME in GitHubPendingTools.names)
    }
    @Test fun namedAliasMapsTypedArgs() {
        val args = JSONObject().put("repository_full_name", "owner/repo").put("query", "fix app").put("state", "open").put("topn", 5)
        val argv = GitHubPrSearch.argv(args)
        assertEquals(cmd + listOf("--state", "open", "--limit", "5"), argv)
        assertEquals("/search/issues?q=fix+app+repo%3Aowner%2Frepo+is%3Apr+is%3Aopen&per_page=5", GitHubPrSearch.route(argv!!)?.path)
    }
    @Test fun exactRepoAndQueryEncoded() {
        val a = cmd.dropLast(1) + "한글 &x=y" + listOf("--sort", "updated", "--order", "asc")
        val route = GitHubPrSearch.route(a)!!
        assertTrue(route.path.contains("%26x%3Dy"))
        assertTrue(route.path.endsWith("&sort=updated&order=asc"))
    }
    @Test fun refusesUnsupportedSelectorsBeforeProvider() {
        for (q in listOf("repo:other/repo","is:issue","org:another","state:closed","fix OR app","\"unclosed","(bad)","a\u0000b")) {
            assertEquals("invalid_arguments", GitHubPrSearch.call(cmd.dropLast(1)+q) { error("provider called") }.getString("error"))
        }
        assertNull(GitHubPrSearch.argv(JSONObject().put("query","fix").put("repository_id",123)))
        for (a in listOf(cmd+listOf("--limit","0"),cmd+listOf("--sort","updated","--sort","created"),cmd+listOf("--order","bad")))
            assertNull(GitHubPrSearch.route(a))
    }
    @Test fun projectedResultRetainsConnectorShape() {
        val out = GitHubPrSearch.call(cmd) { 200 to JSONObject("""{"total_count":1,"incomplete_results":false,"items":[$row]}""") }
        val item = out.getJSONArray("issues").getJSONObject(0)
        assertEquals("Fix",item.getString("display_title")); assertEquals("https://github.com/owner/repo/pull/42",item.getString("display_url"))
    }
    @Test fun rejectsNonPRAndWrongRepository() {
        for (bad in listOf(row.replace("\"pull_request\":{},",""),row.replace("owner/repo","other/repo")))
            assertEquals("github_invalid_response",GitHubPrSearch.call(cmd) { 200 to JSONObject("""{"items":[$bad]}""") }.getString("error"))
    }
    @Test fun providerFailureIsNotEmptySuccess() {
        for ((code, reason) in mapOf(302 to "github_redirect_refused",404 to "github_not_found_or_private",429 to "github_access_denied_or_rate_limited"))
            assertEquals(reason,GitHubPrSearch.call(cmd){code to null}.getString("error"))
        assertEquals("github_invalid_response",GitHubPrSearch.call(cmd){200 to JSONObject()}.getString("error"))
    }
}
