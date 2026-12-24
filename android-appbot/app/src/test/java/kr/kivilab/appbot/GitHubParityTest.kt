package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

/** Phone github_* tools against what GitHub itself answers: complete or explicitly truncated lists, reasons, trim, aliases. */
class GitHubParityTest {
    private fun array(rows: List<JSONObject>) = JSONArray().also { a -> rows.forEach { a.put(it) } }
    private fun param(path: String, name: String) = Regex("[?&]$name=(\\d+)").find(path)!!.groupValues[1].toInt()
    /** A bare-array endpoint holding [n] rows, as PublicSdkActions.getJson reports it (Link header -> _has_next). */
    private fun bare(n: Int, path: String, row: (Int) -> JSONObject): Pair<Int, JSONObject> {
        val size = param(path, "per_page"); val from = (param(path, "page") - 1) * size; val to = minOf(n, from + size)
        return 200 to JSONObject().put("_items", array((from until maxOf(from, to)).map(row))).put("_has_next", to < n)
    }
    private fun files(n: Int, seen: MutableList<String> = mutableListOf()): (String) -> Pair<Int, JSONObject?> = { path ->
        seen.add(path)
        if ("/files" in path) bare(n, path) { JSONObject().put("filename", "f$it") } else 200 to JSONObject().put("changed_files", n)
    }
    private val filesArgv = listOf("git", "pr", "files", "a/b", "1")

    @Test fun fiftySevenFilePrIsComplete() {
        val seen = mutableListOf<String>()
        val out = GitHubExtraReads.call(filesArgv, files(57, seen))
        assertEquals(listOf("/repos/a/b/pulls/1/files?per_page=100&page=1"), seen)
        assertEquals(57, out.getJSONArray("filenames").length())
        assertEquals(57, out.getInt("total_count")); assertFalse(out.getBoolean("truncated"))
    }

    @Test fun hundredAndOneRowsFollowTheSecondPage() {
        val out = GitHubExtraReads.call(listOf("git", "issue", "comments", "a/b", "3")) { path ->
            bare(101, path) { JSONObject().put("id", it + 1).put("body", "c$it") }
        }
        assertEquals(101, out.getJSONArray("comments").length())
        assertEquals("c100", out.getJSONArray("comments").getJSONObject(100).getString("body"))
        assertEquals(101, out.getInt("total_count")); assertFalse(out.getBoolean("truncated"))
    }

    @Test fun capHitIsReportedWithNextPageAndRealTotal() {
        val seen = mutableListOf<String>()
        val out = GitHubExtraReads.call(filesArgv, files(1234, seen))
        assertEquals(1000, out.getInt("returned_count")); assertEquals(1234, out.getInt("total_count"))
        assertTrue(out.getBoolean("truncated")); assertEquals(11, out.getInt("next_page"))
        assertEquals("page_cap", out.getString("truncation_reason"))
        assertEquals(11, seen.size) // ten pages and one total_count lookup
    }

    @Test fun laterPageFailureKeepsRowsAndSaysSo() {
        val out = GitHubExtraReads.call(listOf("git", "pr", "reviews", "a/b", "1")) { path ->
            if (param(path, "page") == 2) 429 to null else bare(150, path) { JSONObject().put("id", it + 1) }
        }
        assertEquals(100, out.getInt("returned_count")); assertTrue(out.getBoolean("truncated"))
        assertEquals("http_429", out.getString("truncation_reason")); assertEquals(2, out.getInt("next_page"))
        assertTrue(out.isNull("total_count"))
    }

    @Test fun explicitPageReadsOnlyThatPage() {
        val argv = GitHubExtraReads.argv("github_list_pr_changed_filenames",
            JSONObject().put("repo_full_name", "a/b").put("pr_number", 1).put("page", 2).put("per_page", 20))!!
        val seen = mutableListOf<String>()
        val out = GitHubExtraReads.call(argv, files(57, seen))
        assertEquals("/repos/a/b/pulls/1/files?per_page=20&page=2", seen.first())
        assertEquals(20, out.getInt("returned_count")); assertEquals("f20", out.getJSONArray("filenames").getString(0))
        assertTrue(out.getBoolean("truncated")); assertEquals(3, out.getInt("next_page")); assertEquals(57, out.getInt("total_count"))
        for (bad in listOf(0, 101)) assertNull(GitHubExtraReads.argv("github_list_pr_changed_filenames",
            JSONObject().put("repo_full_name", "a/b").put("pr_number", 1).put("per_page", bad)))
    }

    @Test fun wrappedListsUseProviderTotalCount() {
        for ((argv, key) in listOf(listOf("git", "actions", "jobs", "a/b", "5") to "jobs",
                listOf("git", "actions", "commit-runs", "a/b", "abcdef1") to "workflow_runs")) {
            val out = GitHubReadTools.call(argv) { path ->
                val from = (param(path, "page") - 1) * 100
                200 to JSONObject().put("total_count", 101).put(key, array((from until minOf(101, from + 100)).map { JSONObject().put("id", it + 1) }))
            }
            assertEquals(101, out.getJSONArray(key).length()); assertEquals(101, out.getInt("total_count"))
            assertFalse(out.getBoolean("truncated"))
        }
        val artifacts = GitHubExtraReads.call(listOf("git", "actions", "artifacts", "a/b", "5", "--page", "1")) {
            200 to JSONObject().put("total_count", 130).put("artifacts", array((0 until 100).map { JSONObject().put("id", it + 1) }))
        }
        assertTrue(artifacts.getBoolean("truncated")); assertEquals(130, artifacts.getInt("total_count"))
    }

    @Test fun combinedStatusKeepsStateAndTotalCount() {
        val out = GitHubExtraReads.call(listOf("git", "commit", "combined-status", "a/b", "abcdef1")) {
            200 to JSONObject("""{"state":"failure","sha":"abcdef1","total_count":1,
                "statuses":[{"context":"ci","state":"failure","target_url":"https://ci.example/1","avatar_url":"x","url":"y"}]}""")
        }
        assertEquals("failure", out.getString("state")); assertEquals(1, out.getInt("total_count"))
        val row = out.getJSONArray("statuses").getJSONObject(0)
        assertEquals("https://ci.example/1", row.getString("target_url"))
        assertFalse(row.has("avatar_url")); assertFalse(row.has("url"))
    }

    @Test fun prSearchSaysWhenMoreMatched() {
        val out = GitHubPrSearch.call(listOf("git", "pr", "search", "a/b", "x")) {
            200 to JSONObject("""{"total_count":45,"items":[{"number":1,"title":"t","pull_request":{},
                "repository_url":"https://api.github.com/repos/a/b","html_url":"https://github.com/a/b/pull/1"}]}""")
        }
        assertTrue(out.getBoolean("truncated")); assertEquals(1, out.getInt("returned_count")); assertEquals(45, out.getInt("total_count"))
    }

    private val noOwner = object : GitHubReadRouter.Owner {
        override fun read(repo: String, run: (String) -> JSONObject) = GitHubWriteTools.error("github_no_matching_current_enrollment")
        override fun issue(query: GitHubIssueDetails.Query) = GitHubWriteTools.error("github_no_matching_current_enrollment")
        override fun enrolledRepository(): String? = null
    }
    private fun enrolled(repo: String, used: MutableList<String> = mutableListOf()) = object : GitHubReadRouter.Owner {
        override fun read(repo2: String, run: (String) -> JSONObject): JSONObject {
            if (repo2 != repo) return GitHubWriteTools.error("github_no_matching_current_enrollment")
            used.add(repo2); return run("fixture-token")
        }
        override fun issue(query: GitHubIssueDetails.Query) = GitHubWriteTools.error("github_no_matching_current_enrollment")
        override fun enrolledRepository() = repo
    }
    /** A private repository: anonymous reads are refused, the fixture token sees it. */
    private val privateRepo: (String, String?) -> Pair<Int, JSONObject?> = { path, token ->
        if (token == null) (if (path.startsWith("/search/")) 422 else 404) to null
        else if ("/comments" in path) 200 to JSONObject().put("_items", array(listOf(JSONObject().put("id", 1)))).put("_has_next", false)
        else 200 to JSONObject().put("total_count", 0).put("jobs", JSONArray())
    }
    private val comments = listOf("git", "issue", "comments", "a/private", "1")

    @Test fun unpairedPrivateReadSaysHowToPairAndNeverUsesTheToken() {
        for (argv in listOf(comments, listOf("git", "actions", "jobs", "a/private", "5"))) {
            val out = GitHubReadRouter.call(argv, release = true, paired = false, owner = enrolled("a/private"), fetch = { p, t ->
                assertNull(t); privateRepo(p, t) })
            assertEquals("github_not_found_or_private", out.getString("error")); assertEquals(404, out.getInt("http_status"))
            assertEquals("github_connection_not_paired", out.getString("owner_error"))
            assertTrue(out.getString("owner_help").contains("Device Bridge"))
        }
        assertEquals("github_owner_access_not_in_this_build",
            GitHubReadRouter.call(comments, false, true, noOwner, privateRepo).getString("owner_error"))
    }

    @Test fun pairedListReadsUseOnlyTheExactEnrollment() {
        val used = mutableListOf<String>()
        val out = GitHubReadRouter.call(comments, true, true, enrolled("a/private", used), privateRepo)
        assertEquals(1, out.getInt("total_count")); assertEquals(listOf("a/private"), used)
        for (other in listOf("a/Private", "a/other")) {
            val refused = GitHubReadRouter.call(comments, true, true, enrolled(other), privateRepo)
            assertEquals("github_no_matching_current_enrollment", refused.getString("owner_error"))
            assertEquals(404, refused.getInt("http_status"))
        }
    }

    @Test fun searchFallsBackOnlyForOneExactRepository() {
        fun run(json: String, used: MutableList<String>) = GitHubReadRouter.call(
            GitHubQueryReads.argv("github_search_issues", JSONObject(json))!!, true, true, enrolled("a/private", used), { p, t ->
                if (t == null) 422 to null else 200 to JSONObject("""{"total_count":0,"items":[]}""") })
        val one = mutableListOf<String>()
        assertEquals(0, run("""{"query":"x","repository_full_name":"a/private"}""", one).getInt("total_count"))
        assertEquals(listOf("a/private"), one)
        val wide = mutableListOf<String>()
        assertEquals(422, run("""{"query":"x","repository_full_name":["a/private","a/b"]}""", wide).getInt("http_status"))
        assertTrue(wide.isEmpty())
    }

    @Test fun jobLog403NamesTheReasonAndHowToSignIn() {
        val denied = GitHubCoreReads.err("github_access_denied").put("http_status", 403).put("stage", "github_api")
        for ((paired, help) in listOf(false to "Device Bridge", true to "git")) {
            val out = GitHubAccess.explainLogs(GitHubAccess.resolve(denied, true, paired,
                { GitHubWriteTools.error("github_no_matching_current_enrollment") }))
            assertEquals("github_access_denied", out.getString("error"))
            assertEquals("github_sign_in_required_for_job_logs", out.getString("reason"))
            assertTrue(out.getString("how_to_sign_in").contains("even for public repositories"))
            assertTrue(out.getString("how_to_sign_in").contains(help))
        }
        val download = JSONObject(denied.toString()).put("stage", "log_download")
        assertSame(download, GitHubAccess.explainLogs(download))
    }

    @Test fun mergeWithoutHeadIsRefusedAndNamesTheHead() {
        val op = GitHubWriteTools.parse(GitHubWriteTools.argv("github_merge_pull_request",
            JSONObject().put("repository_full_name", "a/b").put("pr_number", 4))!!)!!
        val head = "b".repeat(40)
        val out = GitHubWriteTools.headRequired(op) { path ->
            assertEquals("/repos/a/b/pulls/4", path) // a read; the merge route is never requested
            GitHubCoreReads.Wire(200, bytes = """{"head":{"sha":"$head"}}""".toByteArray())
        }
        assertEquals("github_expected_head_sha_required", out.getString("error")); assertFalse(out.getBoolean("merged"))
        assertEquals(head, out.getString("head_sha")); assertTrue(out.getString("message").contains(head))
        val unread = GitHubWriteTools.headRequired(op) { GitHubCoreReads.Wire(404) }
        assertTrue(unread.getString("message").contains("expected_head_sha")); assertFalse(unread.has("head_sha"))
    }

    @Test fun bothRepositorySpellingsAreAcceptedByEveryTool() {
        var checked = 0
        for (schema in GitHubTools.schemas()) {
            val name = schema.getString("name")
            val props = schema.getJSONObject("inputSchema").optJSONObject("properties") ?: continue
            val published = listOf("repository_full_name", "repo_full_name").firstOrNull(props::has) ?: continue
            val other = if (published == "repo_full_name") "repository_full_name" else "repo_full_name"
            val renamed = GitHubTools.alias(name, JSONObject().put(other, "a/b"))!!
            assertEquals(name, "a/b", renamed.getString(published)); assertFalse(name, renamed.has(other))
            assertNull(name, GitHubTools.alias(name, JSONObject().put(other, "a/b").put(published, "a/c")))
            checked++
        }
        assertTrue(checked > 40)
        assertEquals(listOf("git", "pr", "info", "a/b", "7"),
            GitHubTools.argv("github_get_pr_info", JSONObject().put("repo_full_name", "a/b").put("pr_number", 7)))
        assertEquals(listOf("git", "pr", "files", "a/b", "7"),
            GitHubTools.argv("github_list_pr_changed_filenames", JSONObject().put("repository_full_name", "a/b").put("pr_number", 7)))
    }

    @Test fun repliesDropPermissionBlocksAndUserUrls() {
        val raw = """{"_items":[{"id":1,"body":"hi","created_at":"t","html_url":"https://github.com/a/b/issues/1#c","url":"api",
            "author_association":"OWNER","node_id":"n","issue_url":"api",
            "user":{"login":"u","id":2,"avatar_url":"a","followers_url":"f","type":"User","html_url":"h"},
            "performed_via_github_app":{"permissions":{"contents":"write"},"events":["push"]}}],"_has_next":false}"""
        val row = GitHubExtraReads.call(listOf("git", "issue", "comments", "a/b", "1")) { 200 to JSONObject(raw) }
            .getJSONArray("comments").getJSONObject(0)
        assertEquals(setOf("id", "body", "created_at", "html_url", "author_association", "user"), row.keys().asSequence().toSet())
        assertEquals(setOf("login", "id"), row.getJSONObject("user").keys().asSequence().toSet())
    }

    private fun query(tool: String, args: String) = GitHubQueryReads.parse(GitHubQueryReads.argv(tool, JSONObject(args))!!)!!

    @Test fun getRepoByNameOrId() {
        val row = """{"id":9,"full_name":"a/b","default_branch":"main","owner":{"login":"a","id":1,"avatar_url":"x"},
            "permissions":{"admin":true},"forks_url":"api","html_url":"https://github.com/a/b"}"""
        for ((args, path) in listOf("""{"repository_full_name":"a/b"}""" to "/repos/a/b", """{"repository_id":9}""" to "/repositories/9",
                """{"repository_url":"https://github.com/a/b"}""" to "/repos/a/b")) {
            val repo = GitHubQueryReads.call(query("github_get_repo", args)) { assertEquals(path, it); 200 to JSONObject(row) }
                .getJSONObject("repository")
            assertEquals("main", repo.getString("default_branch")); assertFalse(repo.has("permissions")); assertFalse(repo.has("forks_url"))
        }
        assertNull(GitHubQueryReads.argv("github_get_repo", JSONObject()))
        assertNull(GitHubQueryReads.argv("github_get_repo", JSONObject("""{"repository_full_name":"a/.."}""")))
    }

    @Test fun fetchCommitFollowsFilePages() {
        val out = GitHubQueryReads.call(query("github_fetch_commit", """{"repo_full_name":"a/b","commit_sha":"abcdef1"}""")) { path ->
            val from = (param(path, "page") - 1) * 100
            200 to JSONObject().put("sha", "abcdef1").put("files", array((from until minOf(130, from + 100)).map { JSONObject().put("filename", "f$it") }))
        }
        assertEquals(130, out.getJSONObject("commit").getJSONArray("files").length())
        assertEquals(130, out.getInt("total_count")); assertFalse(out.getBoolean("truncated"))
    }

    @Test fun fetchFileDecodesAndRefusesWhatItCannotReturn() {
        val q = query("github_fetch_file", """{"repository_full_name":"a/b","path":"docs/a b.md","ref":"main"}""")
        fun row(bytes: ByteArray) = JSONObject().put("type", "file").put("encoding", "base64").put("path", "docs/a b.md")
            .put("content", java.util.Base64.getMimeEncoder().encodeToString(bytes))
        val text = GitHubQueryReads.call(q) { assertEquals("/repos/a/b/contents/docs/a%20b.md?ref=main", it); 200 to row("héllo".toByteArray()) }
        assertEquals("héllo", text.getString("content")); assertEquals("utf-8", text.getString("encoding"))
        assertEquals("base64", GitHubQueryReads.call(q) { 200 to row(byteArrayOf(0, -1, 2)) }.getString("encoding"))
        assertEquals("github_file_too_large",
            GitHubQueryReads.call(q) { 200 to JSONObject().put("type", "file").put("encoding", "none").put("size", 2_000_000) }.getString("error"))
        assertEquals("github_path_is_a_directory", GitHubQueryReads.call(q) { 200 to JSONObject().put("_items", JSONArray()) }.getString("error"))
        for (bad in listOf("/etc", "a/../b", "a//b")) assertNull(GitHubQueryReads.argv("github_fetch_file",
            JSONObject().put("repository_full_name", "a/b").put("path", bad)))
    }

    @Test fun recentIssuesSkipPullRequestsAcrossPages() {
        val q = query("github_list_recent_issues", """{"repository_full_name":"a/b","top_k":3}""")
        val out = GitHubQueryReads.call(q) { path ->
            bare(105, path) { JSONObject().put("number", it + 1).also { row -> if (it < 101) row.put("pull_request", JSONObject()) } }
        }
        assertEquals(3, out.getJSONArray("issues").length()); assertEquals(102, out.getJSONArray("issues").getJSONObject(0).getInt("number"))
        assertTrue(out.getBoolean("truncated"))
        val unpaired = GitHubReadRouter.call(GitHubQueryReads.argv("github_list_recent_issues", JSONObject())!!, true, false, noOwner,
            { _, _ -> fail("no anonymous request without a repository"); 500 to null })
        assertEquals("github_repository_required", unpaired.getString("error"))
        assertEquals("github_connection_not_paired", unpaired.getString("owner_error"))
    }

    @Test fun issueAndCommitSearchStayInTheNamedScope() {
        val issues = GitHubQueryReads.call(query("github_search_issues", """{"query":"crash","repo_full_name":null,"repository_full_name":"a/b","state":"open"}""")) { path ->
            assertEquals("crash is:issue is:open repo:a/b", URLDecoder.decode(path.substringAfter("?q=").substringBefore("&"), "UTF-8"))
            200 to JSONObject("""{"total_count":30,"items":[{"number":1,"repository_url":"https://api.github.com/repos/a/b"}]}""")
        }
        assertEquals(30, issues.getInt("total_count")); assertTrue(issues.getBoolean("truncated"))
        val commits = GitHubQueryReads.call(query("github_search_commits", """{"query":"fix","org":"acme"}""")) { path ->
            assertTrue(path.startsWith("/search/commits?q=fix+org%3Aacme&per_page=20"))
            200 to JSONObject("""{"total_count":0,"items":[]}""")
        }
        assertFalse(commits.getBoolean("truncated"))
        for (q in listOf("repo:x/y a", "a OR b", "is:pr")) assertNull(GitHubQueryReads.argv("github_search_issues", JSONObject().put("query", q)))
        val foreign = GitHubQueryReads.call(query("github_search_issues", """{"query":"x","repository_full_name":"a/b"}""")) {
            200 to JSONObject("""{"items":[{"repository_url":"https://api.github.com/repos/other/b"}]}""")
        }
        assertEquals("github_invalid_response", foreign.getString("error"))
    }

    @Test fun reviewThreadsGroupRepliesAndDoNotClaimResolution() {
        val out = GitHubQueryReads.call(query("github_list_pull_request_review_threads", """{"repo_full_name":"a/b","pr_number":2}""")) { path ->
            bare(101, path) { JSONObject().put("id", it + 1).put("path", "x").also { row -> if (it > 0) row.put("in_reply_to_id", 1) } }
        }
        assertEquals(1, out.getInt("total_count")); assertFalse(out.getBoolean("truncated"))
        val thread = out.getJSONArray("review_threads").getJSONObject(0)
        assertEquals(101, thread.getJSONArray("comments").length()); assertTrue(thread.isNull("is_resolved"))
    }

    @Test fun implementedReadsLeftThePendingList() {
        for (name in GitHubQueryReads.names) assertFalse(name, name in GitHubPendingTools.names)
        val all = GitHubTools.schemas().map { it.getString("name") }
        assertEquals(all.size, all.toSet().size)
    }
}
