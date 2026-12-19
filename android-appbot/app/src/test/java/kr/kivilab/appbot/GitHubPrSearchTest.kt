package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class GitHubPrSearchTest {
    private fun args(json: String) = GitHubPrSearch.argv(JSONObject(json))!!
    private fun row(repo: String = "owner/project", state: String = "open") = JSONObject()
        .put("repository_url", "https://api.github.com/repos/$repo").put("state", state)
        .put("pull_request", JSONObject()).put("number", 42)
    private fun result(item: JSONObject) = JSONObject().put("items", JSONArray().put(item))
        .put("total_count", 1).put("incomplete_results", false)

    @Test fun schemaPreservesOptionsAndNoLongerClaimsPending() {
        val schema = GitHubPrSearch.schema()
        val fields = schema.getJSONObject("inputSchema").getJSONObject("properties")
        assertEquals(9, fields.length())
        assertTrue(schema.getJSONObject("annotations").getBoolean("readOnlyHint"))
        assertFalse(GitHubPendingTools.names.contains(GitHubPrSearch.NAME))
    }

    @Test fun requestsAreEncodedAndContainsPrAndTypedFilters() {
        val argv = args("""{"query":"fix & regression","org":"Owner","repository_full_name":"Owner/Project","state":"open","sort":"updated","order":"asc","topn":7}""")
        assertEquals(listOf("git","pr","search"), argv.take(3))
        val reply = GitHubPrSearch.call(argv) { route ->
            assertTrue(route.startsWith("/search/issues?q="))
            assertTrue(route.contains("%26"))
            val search = URLDecoder.decode(route.substringAfter("?q=").substringBefore("&"), "UTF-8")
            assertEquals("fix & regression is:pr org:Owner is:open repo:owner/project", search)
            assertTrue(route.endsWith("&per_page=7&sort=updated&order=asc"))
            200 to result(row())
        }
        assertEquals(42, reply.getJSONArray("items").getJSONObject(0).getInt("number"))
    }

    @Test fun idAndExactGithubUrlResolveToRepositoryScope() {
        val argv = args("""{"query":"fix","state":"all","repository_id":[42],"repository_url":"https://github.com/Owner/Project/"}""")
        val paths = mutableListOf<String>()
        val reply = GitHubPrSearch.call(argv) { path ->
            paths += path
            if (path == "/repositories/42") {
                200 to JSONObject().put("id",42).put("full_name","owner/secondary").put("private", false)
            } else {
                200 to result(row("owner/secondary"))
            }
        }
        assertTrue(paths[1].contains("repo%3Aowner%2Fproject"))
        assertTrue(paths[1].contains("repo%3Aowner%2Fsecondary"))
        assertFalse(paths[1].contains("is%3Aall"))
        assertFalse(reply.has("error"))
    }

    @Test fun rejectsInvalidParamsBeforeAnyRequest() {
        for (json in listOf(
            """{"query":"fix","repository_url":"https://github.com.example/a/b"}""",
            """{"query":"fix","repository_url":"https://github.com/a/b?x=c"}""",
            """{"query":"fix","repository_full_name":"a/.."}""",
            """{"query":"fix","repository_id":42.5}""",
            """{"query":"fix","topn":0}""",
            """{"query":"fix","topn":101}""",
            """{"query":"fix","sort":"new"}""",
            """{"query":"fix","order":false}""",
            """{"query":"fix","token":"secret"}"""
        )) {
            assertNull(json, GitHubPrSearch.argv(JSONObject(json)))
            assertEquals("invalid_arguments", GitHubPrSearch.call(listOf("git","pr","search",json)) {
                fail("invalid arguments must never make a request")
                200 to null
            }.getString("error"))
        }
    }

    @Test fun rejectsIssueWrongRepositoryWrongStateAndExcessResults() {
        val argv = args("""{"query":"fix","state":"open","repository_full_name":"owner/project","topn":1}""")
        val issue = row().also { it.remove("pull_request") }
        val excess = result(row()).put("items", JSONArray().put(row()).put(row())).put("total_count", 2)
        for (body in listOf(result(issue), result(row("other/project")), result(row(state = "closed")), excess)) {
            assertEquals("github_invalid_response", GitHubPrSearch.call(argv) { 200 to body }.getString("error"))
        }
    }

    @Test fun rateLimitRedirectAndSearchSyntaxFailuresAreDistinct() {
        val argv = args("""{"query":"fix"}""")
        for ((code,error) in listOf(429 to "github_access_denied_or_rate_limited",302 to "github_redirect_refused",422 to "github_invalid_search")) {
            val reply = GitHubPrSearch.call(argv) { code to null }
            assertEquals(error, reply.getString("error"))
            assertEquals(code, reply.getInt("http_status"))
        }
    }
}
