package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubReadToolsTest {
    @Test fun jobsKeepLongIdAndResponseShape() {
        val argv = GitHubReadTools.argv("github_fetch_workflow_run_jobs", JSONObject()
            .put("repo_full_name","owner/repo").put("run_id",49746454897L))!!
        val response = GitHubReadTools.call(argv) {
            assertEquals("/repos/owner/repo/actions/runs/49746454897/jobs?filter=latest&per_page=100&page=1",it)
            200 to JSONObject("""{"jobs":[{"id":91,"status":"completed"}]}""")
        }
        assertEquals(91,response.getJSONArray("jobs").getJSONObject(0).getInt("id"))
    }
    @Test fun commitRunEventIsPreserved() {
        val argv = GitHubReadTools.argv("github_fetch_commit_workflow_runs", JSONObject()
            .put("repo_full_name","owner/repo").put("commit_sha","abcdef123").put("event","pull_request"))!!
        assertEquals("/repos/owner/repo/actions/runs?head_sha=abcdef123&event=pull_request",GitHubReadTools.route(argv)?.path)
    }
    @Test fun optionalEventCanBeOmitted() {
        val argv = GitHubReadTools.argv("github_fetch_commit_workflow_runs", JSONObject()
            .put("repo_full_name","owner/repo").put("commit_sha","abcdef123").put("event",JSONObject.NULL))!!
        assertEquals("/repos/owner/repo/actions/runs?head_sha=abcdef123",GitHubReadTools.route(argv)?.path)
    }
    @Test fun prValidatesNumberAndKeepsPayload() {
        val argv = listOf("git","pr","view","owner/repo","42")
        assertEquals("Fix",GitHubReadTools.call(argv) { 200 to JSONObject("""{"number":42,"title":"Fix","state":"open"}""") }.getString("title"))
        assertEquals("github_invalid_response",GitHubReadTools.call(argv) { 200 to JSONObject("""{"number":43,"title":"Wrong"}""") }.getString("error"))
    }
    @Test fun malformedArgumentsNeverFetch() {
        for (args in listOf(listOf("git","actions","jobs","owner/..","4"),
            listOf("git","actions","jobs","https://github.com/owner/repo","4"),
            listOf("git","actions","jobs","owner/repo","9999999999999999999"),
            listOf("git","actions","commit-runs","owner/repo","abcdef123","--event","bad event"))) {
            assertEquals("invalid_arguments",GitHubReadTools.call(args) { fail("provider called"); 500 to null }.getString("error"))
        }
        for (bad in listOf("42",42.5)) assertNull(GitHubReadTools.argv("github_fetch_pr",
            JSONObject().put("repo_full_name","owner/repo").put("pr_number",bad)))
        assertNull(GitHubReadTools.argv("github_fetch_pr",JSONObject().put("repo_full_name","owner/repo").put("pr_number",1).put("extra",true)))
    }
    @Test fun providerFailuresAreDistinct() {
        val args = listOf("git","actions","jobs","owner/repo","1")
        for ((status,reason) in mapOf(302 to "github_redirect_refused",404 to "github_not_found_or_private",429 to "github_access_denied_or_rate_limited")) {
            assertEquals(reason,GitHubReadTools.call(args) { status to null }.getString("error"))
        }
        assertEquals("github_invalid_response",GitHubReadTools.call(args) { 200 to JSONObject() }.getString("error"))
    }
}
