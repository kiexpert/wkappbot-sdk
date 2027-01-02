package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `github_list_releases` and `github_get_release`: the release reads the connector had no tool name for. */
class GitHubReleaseReadsTest {
    private fun list(json: String) = GitHubReleaseReads.argv("github_list_releases", JSONObject(json))?.let(GitHubReleaseReads::parse)
    private fun get(json: String) = GitHubReleaseReads.argv("github_get_release", JSONObject(json))?.let(GitHubReleaseReads::parse)

    @Test fun schemasAndArgumentValidation() {
        val names = GitHubReleaseReads.schemas().map { it.getString("name") }.toSet()
        assertEquals(setOf("github_list_releases", "github_get_release"), names)
        assertNull(list("{}"))
        assertNull(list("""{"repo_full_name":"a/b","page":0}"""))
        assertNull(list("""{"repo_full_name":"a/b","per_page":101}"""))
        assertNull(list("""{"repo_full_name":"not a repo"}"""))
        assertNull(get("""{"repo_full_name":"a/b","tag":"../x"}"""))
        assertNull(get("""{"repo_full_name":"a/b","tag":"bad tag"}"""))
        assertNull(get("""{"repo_full_name":"a/b","page":1}"""))
        val ql = list("""{"repo_full_name":"a/b","page":2,"per_page":10}""")!!
        assertEquals("list-releases", ql.verb); assertEquals("a/b", ql.repo)
        val qg = get("""{"repo_full_name":"a/b","tag":"v1.2.3-rc1"}""")!!
        assertEquals("get-release", qg.verb); assertEquals("v1.2.3-rc1", qg.tag)
        val latest = get("""{"repo_full_name":"a/b"}""")!!
        assertNull(latest.tag)
    }

    @Test fun listIsPagedAndTrimmed() {
        val q = list("""{"repo_full_name":"a/b"}""")!!
        val paths = ArrayList<String>()
        val out = GitHubReleaseReads.call(q) { path ->
            paths += path
            if ("page=1" in path) 200 to JSONObject().put("_items", JSONArray(listOf(
                JSONObject().put("id", 1).put("tag_name", "v1").put("url", "https://api.github.com/x")
                    .put("author", JSONObject().put("login", "octo").put("id", 9).put("node_id", "n")))))
            else 200 to JSONObject().put("_items", JSONArray())
        }
        assertEquals("/repos/a/b/releases?per_page=100&page=1", paths.single())
        assertEquals(1, out.getJSONArray("releases").length())
        assertEquals("v1", out.getJSONArray("releases").getJSONObject(0).getString("tag_name"))
        assertEquals("octo", out.getJSONArray("releases").getJSONObject(0).getJSONObject("author").getString("login"))
        assertFalse(out.toString().contains("node_id"))
        assertFalse(out.getBoolean("truncated"))
    }

    @Test fun latestOrTaggedReleaseAndFailures() {
        val latest = get("""{"repo_full_name":"a/b"}""")!!
        var path = ""
        val out = GitHubReleaseReads.call(latest) { p ->
            path = p
            200 to JSONObject("""{"id":5,"tag_name":"v2.0.0","name":"","html_url":"https://github.com/a/b/releases/tag/v2.0.0"}""")
        }
        assertEquals("/repos/a/b/releases/latest", path)
        assertEquals("v2.0.0", out.getString("tag_name"))
        assertEquals("v2.0.0", out.getString("display_title"))
        assertEquals("https://github.com/a/b/releases/tag/v2.0.0", out.getString("url"))
        val tagged = get("""{"repo_full_name":"a/b","tag":"release/1.0"}""")!!
        var p2 = ""
        GitHubReleaseReads.call(tagged) { p -> p2 = p; 404 to null }
        assertTrue(p2, p2 == "/repos/a/b/releases/tags/release%2F1.0")
        assertEquals("github_not_found_or_private", GitHubReleaseReads.call(tagged) { _ -> 404 to null }.getString("error"))
        assertEquals("github_invalid_response", GitHubReleaseReads.call(tagged) { _ -> 200 to JSONObject("{}") }.getString("error"))
        assertEquals("github_network_error", GitHubReleaseReads.call(tagged) { _ -> throw java.io.IOException("x") }.getString("error"))
        assertEquals("github_access_denied_or_rate_limited",
            GitHubReleaseReads.call(latest) { _ -> 403 to null }.getString("error"))
    }
}
