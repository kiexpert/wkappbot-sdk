package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubPublicReadsTest {
    private fun argv(name: String, json: String) = GitHubPublicReads.argv(name, JSONObject(json))!!
    private fun param(path: String, name: String) = Regex("[?&]$name=(\\d+)").find(path)!!.groupValues[1].toInt()

    /** A bare-array endpoint holding [n] rows, as PublicSdkActions.getJson reports it (Link header -> _has_next). */
    private fun bare(n: Int, path: String, row: (Int) -> JSONObject): Pair<Int, JSONObject> {
        val size = param(path, "per_page"); val from = (param(path, "page") - 1) * size; val to = minOf(n, from + size)
        return 200 to JSONObject().put("_items", JSONArray((from until maxOf(from, to)).map(row)))
            .put("_has_next", to < n)
    }

    @Test fun everySchemaPublishesReadOnlyContractAndRoutes() {
        assertEquals(4, GitHubPublicReads.schemas().size)
        assertEquals(GitHubPublicReads.names, GitHubPublicReads.schemas().map { it.getString("name") }.toSet())
        for (schema in GitHubPublicReads.schemas()) {
            val ann = schema.getJSONObject("annotations")
            assertTrue(ann.getBoolean("readOnlyHint")); assertFalse(ann.getBoolean("destructiveHint"))
            assertTrue(ann.getBoolean("openWorldHint"))
            assertFalse(schema.getJSONObject("inputSchema").getBoolean("additionalProperties"))
            assertEquals(schema.getString("name"), GitHubTools.schemas().first { it.getString("name") == schema.getString("name") }.getString("name"))
        }
        for (name in listOf(GitHubPublicReads.COMMENT_REACTIONS, GitHubPublicReads.PR_REACTIONS,
                GitHubPublicReads.REVIEW_COMMENT_REACTIONS)) {
            val id = if (name == GitHubPublicReads.PR_REACTIONS) "pr_number" else "comment_id"
            val direct = GitHubTools.argv(name, JSONObject().put("repo_full_name", "owner/repo").put(id, 12))!!
            assertEquals("owner/repo", GitHubPublicReads.parse(direct)!!.repo)
            assertEquals(12L, GitHubPublicReads.parse(direct)!!.number)
            val alias = GitHubTools.argv(name, JSONObject().put("repository_full_name", "owner/repo").put(id, 12))!!
            assertEquals("owner/repo", GitHubPublicReads.parse(alias)!!.repo)
            assertNull(GitHubTools.argv(name, JSONObject().put("repo_full_name", "owner/repo")
                .put("repository_full_name", "other/repo").put(id, 12)))
        }
        val search = GitHubTools.argv(GitHubPublicReads.SEARCH_REPOSITORIES, JSONObject().put("query", "appbot").put("topn", 5))!!
        assertEquals("appbot", GitHubPublicReads.parse(search)!!.query)
        assertTrue(GitHubReadRouter.owns(directReaction()))
    }

    private fun directReaction() = argv("github_get_issue_comment_reactions",
        """{"repo_full_name":"owner/repo","comment_id":12}""")

    @Test fun reactionsUseEachObjectsOwnRoute() {
        val routes = listOf(
            Triple(argv("github_get_issue_comment_reactions", """{"repo_full_name":"owner/repo","comment_id":12}"""),
                "/repos/owner/repo/issues/comments/12/reactions?per_page=100&page=1", "issues"),
            Triple(argv("github_get_pr_reactions", """{"repo_full_name":"owner/repo","pr_number":42}"""),
                "/repos/owner/repo/issues/42/reactions?per_page=100&page=1", "issues"),
            Triple(argv("github_get_pr_review_comment_reactions", """{"repo_full_name":"owner/repo","comment_id":77}"""),
                "/repos/owner/repo/pulls/comments/77/reactions?per_page=100&page=1", "pulls")
        )
        for ((a, expected, _) in routes) {
            val seen = mutableListOf<String>()
            val out = GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { path ->
                seen += path
                200 to JSONObject().put("_items", JSONArray().put(JSONObject().put("id", 9)
                    .put("content", "+1").put("user", JSONObject().put("login", "alice").put("id", 5).put("url", "u"))))
                    .put("_has_next", false)
            }
            assertEquals(listOf(expected), seen)
            val reaction = out.getJSONArray("reactions").getJSONObject(0)
            assertEquals("+1", reaction.getString("content"))
            assertEquals("alice", reaction.getJSONObject("user").getString("login"))
            assertFalse(reaction.getJSONObject("user").has("url"))
            assertEquals(1, out.getInt("total_count")); assertEquals(1, out.getInt("returned_count"))
            assertFalse(out.getBoolean("truncated"))
        }
    }

    @Test fun reactionsFollowPagesAndReportWhatWasCut() {
        val a = argv("github_get_pr_reactions", """{"repo_full_name":"owner/repo","pr_number":42}""")
        val out = GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { path -> bare(101, path) { JSONObject().put("id", it + 1) } }
        assertEquals(101, out.getJSONArray("reactions").length())
        assertEquals(101, out.getInt("total_count")); assertFalse(out.getBoolean("truncated"))

        val cut = GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { path ->
            if (param(path, "page") == 2) 429 to null else bare(150, path) { JSONObject().put("id", it + 1) }
        }
        assertEquals(100, cut.getInt("returned_count")); assertTrue(cut.getBoolean("truncated"))
        assertEquals("http_429", cut.getString("truncation_reason")); assertEquals(2, cut.getInt("next_page"))
        assertTrue(cut.isNull("total_count"))
    }

    @Test fun searchPutsOrgAsTypedScopeAndCapsToTopn() {
        val a = argv("github_search_repositories", """{"query":"appbot stt","org":"kiexpert","topn":2}""")
        val seen = mutableListOf<String>()
        val out = GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { path ->
            seen += path
            200 to JSONObject().put("total_count", 3).put("incomplete_results", false).put("items", JSONArray()
                .put(repo("kiexpert/wkappbot-sdk")).put(repo("kiexpert/other")).put(repo("kiexpert/third")))
        }
        assertEquals(listOf("/search/repositories?q=appbot+stt+org%3Akiexpert&per_page=2&page=1"), seen)
        assertEquals(2, out.getJSONArray("repositories").length())
        assertEquals(2, out.getInt("returned_count")); assertEquals(3, out.getInt("total_count"))
        assertTrue(out.getBoolean("truncated")); assertFalse(out.getBoolean("incomplete_results"))
        val row = out.getJSONArray("repositories").getJSONObject(0)
        assertEquals("kiexpert/wkappbot-sdk", row.getString("full_name"))
        assertFalse(row.has("owner")); assertFalse(row.has("url"))
    }

    private fun repo(full: String) = JSONObject().put("id", 1).put("full_name", full).put("private", false)
        .put("html_url", "https://github.com/$full").put("url", "https://api.github.com/repos/$full")
        .put("owner", JSONObject().put("login", full.substringBefore('/')).put("id", 2).put("url", "u"))

    @Test fun searchHonoursExplicitPagingAndReportsIncomplete() {
        val a = argv("github_search_repositories", """{"query":"rust","per_page":5,"page":3}""")
        val out = GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { path ->
            assertEquals("/search/repositories?q=rust&per_page=5&page=3", path)
            200 to JSONObject().put("total_count", 40).put("incomplete_results", true)
                .put("items", JSONArray().put(repo("a/b")))
        }
        assertEquals(1, out.getInt("returned_count")); assertEquals(40, out.getInt("total_count"))
        assertTrue(out.getBoolean("truncated")); assertTrue(out.getBoolean("incomplete_results"))

        val plain = argv("github_search_repositories", """{"query":"rust","topn":null}""")
        GitHubPublicReads.call(GitHubPublicReads.parse(plain)!!) { path ->
            assertEquals("/search/repositories?q=rust&per_page=30&page=1", path)
            200 to JSONObject().put("total_count", 0).put("items", JSONArray())
        }
    }

    @Test fun failuresAndInvalidArgumentsNeverLookLikeResults() {
        val a = argv("github_get_pr_review_comment_reactions", """{"repo_full_name":"a/b","comment_id":7}""")
        assertEquals("github_not_found_or_private", GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { 404 to null }.getString("error"))
        assertEquals(404, GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { 404 to null }.getInt("http_status"))
        assertEquals("github_invalid_response", GitHubPublicReads.call(GitHubPublicReads.parse(a)!!) { 200 to JSONObject() }.getString("error"))
        val s = argv("github_search_repositories", """{"query":"x"}""")
        val bad = GitHubPublicReads.call(GitHubPublicReads.parse(s)!!) { 422 to null }
        assertEquals("github_http_error", bad.getString("error")); assertEquals(422, bad.getInt("http_status"))
        assertEquals("github_invalid_response", GitHubPublicReads.call(GitHubPublicReads.parse(s)!!) { 200 to JSONObject() }.getString("error"))

        for ((name, json) in listOf(
            "github_get_issue_comment_reactions" to """{"repo_full_name":"owner/repo","comment_id":0}""",
            "github_get_issue_comment_reactions" to """{"repo_full_name":"owner/..","comment_id":5}""",
            "github_get_issue_comment_reactions" to """{"repo_full_name":"owner/repo","comment_id":5,"extra":1}""",
            "github_get_pr_reactions" to """{"repo_full_name":"owner/repo","pr_number":5,"per_page":101}""",
            "github_get_pr_review_comment_reactions" to """{"repo_full_name":"owner/repo","comment_id":"7"}""",
            "github_search_repositories" to """{"query":""}""",
            "github_search_repositories" to """{"query":"repo:other/x"}""",
            "github_search_repositories" to """{"query":"a OR b"}""",
            "github_search_repositories" to """{"query":"x","topn":101}""",
            "github_search_repositories" to """{"query":"x","per_page":0}""",
            "github_search_repositories" to """{"query":"x","org":"bad org"}""",
            "github_search_repositories" to """{"query":"x","page":0}""",
            "github_search_repositories" to """{"query":"x","state":"open"}"""
        )) assertNull("$name $json", GitHubPublicReads.argv(name, JSONObject(json)))
        assertNull(GitHubPublicReads.parse(listOf("git", "read", "invalid-verb", "{}")))
    }

    @Test fun routerWiresAnonymousReadsAndNamesTheEnrollmentGate() {
        val a = directReaction()
        val owner = object : GitHubReadRouter.Owner {
            override fun read(repo: String, run: (String) -> JSONObject) = run("token")
            override fun issue(query: GitHubIssueDetails.Query) = JSONObject()
            override fun enrolledRepository(): String? = "owner/repo"
        }
        val ok = GitHubReadRouter.call(a, release = true, paired = true, owner = owner) { path, token ->
            assertNull(token); assertEquals("/repos/owner/repo/issues/comments/12/reactions?per_page=100&page=1", path)
            200 to JSONObject().put("_items", JSONArray().put(JSONObject().put("id", 1).put("content", "heart")))
                .put("_has_next", false)
        }
        assertEquals("heart", ok.getJSONArray("reactions").getJSONObject(0).getString("content"))
        val denied = GitHubReadRouter.call(a, release = true, paired = false, owner = owner) { _, _ -> 404 to null }
        assertEquals("github_not_found_or_private", denied.getString("error"))
        assertEquals(GitHubAccess.NOT_PAIRED, denied.getString("owner_error"))
        val search = argv("github_search_repositories", """{"query":"x"}""")
        val searchDenied = GitHubReadRouter.call(search, release = true, paired = false, owner = owner) { _, _ -> 403 to null }
        assertEquals(403, searchDenied.getInt("http_status"))
        assertEquals(GitHubAccess.NOT_PAIRED, searchDenied.getString("owner_error"))
    }
}
