package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubAccountReadsTest {
    private fun argv(name: String, json: String) = GitHubAccountReads.argv(name, JSONObject(json))!!
    private fun param(path: String, name: String) = Regex("[?&]$name=(\\d+)").find(path)!!.groupValues[1].toInt()

    /** A bare-array endpoint holding [n] rows, as PublicSdkActions.getJson reports it (Link header -> _has_next). */
    private fun bare(n: Int, path: String, row: (Int) -> JSONObject): Pair<Int, JSONObject> {
        val size = param(path, "per_page"); val from = (param(path, "page") - 1) * size; val to = minOf(n, from + size)
        return 200 to JSONObject().put("_items", JSONArray((from until maxOf(from, to)).map(row)))
            .put("_has_next", to < n)
    }

    private fun repo(full: String) = JSONObject().put("id", 1).put("full_name", full).put("private", false)
        .put("fork", false).put("default_branch", "main").put("html_url", "https://github.com/$full")
        .put("url", "https://api.github.com/repos/$full").put("owner", JSONObject().put("login", full.substringBefore('/')).put("id", 2))

    @Test fun everySchemaPublishesReadOnlyContractAndRoutes() {
        assertEquals(6, GitHubAccountReads.schemas().size)
        assertEquals(GitHubAccountReads.names, GitHubAccountReads.schemas().map { it.getString("name") }.toSet())
        for (schema in GitHubAccountReads.schemas()) {
            val ann = schema.getJSONObject("annotations")
            assertTrue(ann.getBoolean("readOnlyHint")); assertFalse(ann.getBoolean("destructiveHint"))
            assertTrue(ann.getBoolean("openWorldHint"))
            assertFalse(schema.getJSONObject("inputSchema").getBoolean("additionalProperties"))
            assertEquals(schema.getString("name"),
                GitHubTools.schemas().first { it.getString("name") == schema.getString("name") }.getString("name"))
            assertFalse(schema.getString("name") in GitHubPendingTools.names)
        }
        for (name in listOf(GitHubAccountReads.PROFILE, GitHubAccountReads.USER_LOGIN, GitHubAccountReads.USER_ORGS,
                GitHubAccountReads.USER_ORG_MEMBERSHIPS)) {
            assertNotNull(GitHubTools.argv(name, JSONObject()))
            assertNull(GitHubTools.argv(name, JSONObject().put("owner", "kiexpert")))
        }
        val perm = GitHubTools.argv(GitHubAccountReads.COLLABORATOR_PERMISSION,
            JSONObject().put("repository_full_name", "owner/repo").put("username", "alice"))!!
        assertEquals("owner/repo", GitHubAccountReads.parse(perm)!!.repo)
        assertEquals("alice", GitHubAccountReads.parse(perm)!!.username)
        val alias = GitHubTools.argv(GitHubAccountReads.COLLABORATOR_PERMISSION,
            JSONObject().put("repo_full_name", "owner/repo").put("username", "alice"))!!
        assertEquals("owner/repo", GitHubAccountReads.parse(alias)!!.repo)
        assertTrue(GitHubReadRouter.owns(perm))
        val list = GitHubTools.argv(GitHubAccountReads.LIST_REPOSITORIES,
            JSONObject().put("owner", "kiexpert").put("page_offset", 1).put("page_size", 50))!!
        val q = GitHubAccountReads.parse(list)!!
        assertEquals("kiexpert", q.owner); assertEquals(1, q.pageOffset); assertEquals(50, q.pageSize)
        assertFalse(q.ownerOnly)
        assertTrue(GitHubReadRouter.owns(list))
        assertTrue(GitHubAccountReads.parse(argv(GitHubAccountReads.LIST_REPOSITORIES, "{}"))!!.ownerOnly)
        assertTrue(GitHubAccountReads.parse(argv(GitHubAccountReads.PROFILE, "{}"))!!.ownerOnly)
    }

    @Test fun profileAndLoginReadTheAuthenticatedAccount() {
        val body = JSONObject("""{"login":"kiexpert","id":7426768,"name":"Will Kim","company":"KIVI LAB","blog":"","location":"Seoul","email":null,"bio":"builder","twitter_username":"x","avatar_url":"https://avatars.githubusercontent.com/u/1","html_url":"https://github.com/kiexpert","public_repos":12,"followers":3,"following":1,"created_at":"t","updated_at":"u","permissions":{"admin":true},"repos_url":"u","type":"User"}""")
        val profile = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.PROFILE, "{}"))!!) { path ->
            assertEquals("/user", path); 200 to body
        }
        assertEquals("kiexpert", profile.getJSONObject("profile").getString("login"))
        assertEquals("Will Kim", profile.getString("display_title"))
        assertEquals("https://github.com/kiexpert", profile.getString("display_url"))
        assertFalse(profile.getJSONObject("profile").has("permissions"))
        assertFalse(profile.getJSONObject("profile").has("repos_url"))
        val unnamed = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.PROFILE, "{}"))!!) { 200 to JSONObject().put("login", "kiexpert").put("id", 7) }
        assertEquals("kiexpert", unnamed.getString("display_title"))
        val login = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.USER_LOGIN, "{}"))!!) { path ->
            assertEquals("/user", path); 200 to body
        }
        assertEquals("kiexpert", login.getString("login")); assertEquals(7426768L, login.getLong("id"))
        assertEquals("kiexpert", login.getString("display_title"))
        assertEquals("github_invalid_response",
            GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.USER_LOGIN, "{}"))!!) { 200 to JSONObject() }.getString("error"))
        val denied = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.PROFILE, "{}"))!!) { 401 to null }
        assertEquals("github_access_denied_or_rate_limited", denied.getString("error")); assertEquals(401, denied.getInt("http_status"))
    }

    @Test fun listRepositoriesUsesTheOwnersPublicListOrThePairedAccount() {
        val seen = mutableListOf<String>()
        val public = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.LIST_REPOSITORIES, """{"owner":"kiexpert"}"""))!!) { path ->
            seen += path; bare(3, path) { repo("kiexpert/r$it") }
        }
        assertEquals(listOf("/users/kiexpert/repos?per_page=100&page=1"), seen)
        assertEquals(3, public.getJSONArray("repositories").length())
        assertEquals(3, public.getInt("total_count")); assertFalse(public.getBoolean("truncated"))
        val row = public.getJSONArray("repositories").getJSONObject(0)
        assertEquals("kiexpert/r0", row.getString("full_name")); assertFalse(row.has("owner")); assertFalse(row.has("url"))

        val mine = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.LIST_REPOSITORIES, "{}"))!!) { path ->
            seen += path; bare(101, path) { repo("a/r$it") }
        }
        assertEquals("/user/repos?per_page=100&page=1", seen[1]); assertEquals("/user/repos?per_page=100&page=2", seen[2])
        assertEquals(101, mine.getJSONArray("repositories").length())
        assertEquals(101, mine.getInt("total_count")); assertFalse(mine.getBoolean("truncated"))

        // page_offset is a 0-based page index: page_offset 1 is GitHub page 2.
        val paged = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.LIST_REPOSITORIES,
            """{"owner":"kiexpert","page_offset":1,"page_size":50}"""))!!) { path ->
            seen += path; bare(120, path) { repo("kiexpert/r$it") }
        }
        assertEquals("/users/kiexpert/repos?per_page=50&page=2", seen.last())
        assertEquals(50, paged.getInt("returned_count")); assertTrue(paged.getBoolean("truncated"))
        assertEquals("single_page_requested", paged.getString("truncation_reason")); assertEquals(3, paged.getInt("next_page"))
        assertTrue(paged.isNull("total_count"))

        val sizeOnly = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.LIST_REPOSITORIES, """{"page_size":20}"""))!!) { path ->
            seen += path; bare(20, path) { repo("a/r$it") }
        }
        assertEquals("/user/repos?per_page=20&page=1", seen.last())
        assertEquals(20, sizeOnly.getInt("returned_count")); assertFalse(sizeOnly.getBoolean("truncated"))
        assertEquals("github_not_found_or_private",
            GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.LIST_REPOSITORIES, """{"owner":"nobody"}"""))!!) { 404 to null }.getString("error"))
    }

    @Test fun userOrganizationsAndMembershipsAreTrimmed() {
        val orgs = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.USER_ORGS, "{}"))!!) { path ->
            assertEquals("/user/orgs?per_page=100&page=1", path)
            200 to JSONObject().put("_items", JSONArray().put(JSONObject().put("login", "kivilab").put("id", 9)
                .put("description", "lab").put("url", "u").put("avatar_url", "a"))).put("_has_next", false)
        }
        assertEquals(setOf("login", "id"), orgs.getJSONArray("orgs").getJSONObject(0).keys().asSequence().toSet())
        assertEquals(1, orgs.getInt("total_count")); assertFalse(orgs.getBoolean("truncated"))

        val memberships = GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.USER_ORG_MEMBERSHIPS, "{}"))!!) { path ->
            assertEquals("/user/memberships/orgs?per_page=100&page=1", path)
            200 to JSONObject().put("_items", JSONArray().put(JSONObject().put("state", "active").put("role", "admin")
                .put("organization", JSONObject().put("login", "kivilab").put("id", 9).put("url", "u"))
                .put("user", JSONObject().put("login", "kiexpert").put("id", 7).put("avatar_url", "a")).put("url", "u")))
                .put("_has_next", false)
        }
        val row = memberships.getJSONArray("memberships").getJSONObject(0)
        assertEquals("active", row.getString("state")); assertEquals("admin", row.getString("role"))
        assertEquals("kivilab", row.getJSONObject("organization").getString("login"))
        assertFalse(row.getJSONObject("organization").has("url"))
        assertEquals(setOf("login", "id"), row.getJSONObject("user").keys().asSequence().toSet())
        assertFalse(row.has("url"))
        assertEquals("github_invalid_response",
            GitHubAccountReads.call(GitHubAccountReads.parse(argv(GitHubAccountReads.USER_ORGS, "{}"))!!) { 200 to JSONObject() }.getString("error"))
    }

    @Test fun collaboratorPermissionReadsOneRepository() {
        val a = argv(GitHubAccountReads.COLLABORATOR_PERMISSION,
            """{"repository_full_name":"kiexpert/wkappbot-sdk","username":"kiexpert"}""")
        val out = GitHubAccountReads.call(GitHubAccountReads.parse(a)!!) { path ->
            assertEquals("/repos/kiexpert/wkappbot-sdk/collaborators/kiexpert/permission", path)
            200 to JSONObject("""{"permission":"admin","role_name":"admin","user":{"login":"kiexpert","id":7426768,"avatar_url":"a","url":"u","permissions":{"admin":true}}}""")
        }
        assertEquals("admin", out.getString("permission")); assertEquals("admin", out.getString("role_name"))
        assertEquals("kiexpert/wkappbot-sdk", out.getString("repository_full_name")); assertEquals("kiexpert", out.getString("username"))
        assertEquals(setOf("login", "id"), out.getJSONObject("user").keys().asSequence().toSet())
        assertEquals("github_invalid_response",
            GitHubAccountReads.call(GitHubAccountReads.parse(a)!!) { 200 to JSONObject().put("role_name", "admin") }.getString("error"))
        val denied = GitHubAccountReads.call(GitHubAccountReads.parse(a)!!) { 404 to null }
        assertEquals("github_not_found_or_private", denied.getString("error")); assertEquals(404, denied.getInt("http_status"))
    }

    @Test fun invalidArgumentsAreRejectedBeforeTransport() {
        for ((name, json) in listOf(
            GitHubAccountReads.PROFILE to """{"extra":1}""",
            GitHubAccountReads.USER_LOGIN to """{"owner":"kiexpert"}""",
            GitHubAccountReads.USER_ORGS to """{"per_page":100}""",
            GitHubAccountReads.USER_ORG_MEMBERSHIPS to """{"page":1}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"owner":"bad owner"}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"owner":7}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"page_offset":-1}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"page_offset":1000}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"page_size":0}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"page_size":101}""",
            GitHubAccountReads.LIST_REPOSITORIES to """{"page":1}""",
            GitHubAccountReads.COLLABORATOR_PERMISSION to """{"repository_full_name":"owner/..","username":"alice"}""",
            GitHubAccountReads.COLLABORATOR_PERMISSION to """{"repository_full_name":"owner/repo"}""",
            GitHubAccountReads.COLLABORATOR_PERMISSION to """{"repository_full_name":"owner/repo","username":"bad user"}""",
            GitHubAccountReads.COLLABORATOR_PERMISSION to """{"repository_full_name":"owner/repo","username":"alice","extra":1}"""
        )) assertNull("$name $json", GitHubAccountReads.argv(name, JSONObject(json)))
        assertNull(GitHubAccountReads.parse(listOf("git", "read", "invalid-verb", "{}")))
        assertNotNull(GitHubAccountReads.argv(GitHubAccountReads.LIST_REPOSITORIES, JSONObject("""{"owner":null,"page_offset":null}""")))
        assertNotNull(GitHubAccountReads.argv(GitHubAccountReads.LIST_REPOSITORIES, JSONObject("""{"page_offset":0}""")))
    }

    private val noEnrollment = object : GitHubReadRouter.Owner {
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

    @Test fun accountReadsNeedThePairedOwnerAndUseOnlyTheEnrolledBinding() {
        val profile = argv(GitHubAccountReads.PROFILE, "{}")
        val unpaired = GitHubReadRouter.call(profile, release = true, paired = false, owner = enrolled("a/b")) { _, _ ->
            fail("no request without the owner connection"); 500 to null
        }
        assertEquals("github_repository_required", unpaired.getString("error"))
        assertEquals("github_connection_not_paired", unpaired.getString("owner_error"))
        assertEquals("github_owner_access_not_in_this_build",
            GitHubReadRouter.call(profile, false, true, enrolled("a/b")) { _, _ -> 500 to null }.getString("owner_error"))
        val notEnrolled = GitHubReadRouter.call(profile, true, true, noEnrollment) { _, _ -> 500 to null }
        assertEquals("github_repository_required", notEnrolled.getString("error"))
        assertEquals("github_no_matching_current_enrollment", notEnrolled.getString("owner_error"))
        val used = mutableListOf<String>()
        var token: String? = null
        val ok = GitHubReadRouter.call(profile, true, true, enrolled("a/b", used)) { path, t ->
            token = t; assertEquals("/user", path)
            200 to JSONObject().put("login", "kiexpert").put("id", 7).put("html_url", "https://github.com/kiexpert")
        }
        assertEquals(listOf("a/b"), used); assertEquals("fixture-token", token)
        assertEquals("kiexpert", ok.getJSONObject("profile").getString("login"))

        // list_repositories with an owner is that account's public list: never the paired credential.
        val usedBefore = used.toList()
        val repos = argv(GitHubAccountReads.LIST_REPOSITORIES, """{"owner":"kiexpert"}""")
        val public = GitHubReadRouter.call(repos, true, true, enrolled("a/b", used)) { path, t ->
            assertNull(t); assertEquals("/users/kiexpert/repos?per_page=100&page=1", path)
            200 to JSONObject().put("_items", JSONArray().put(repo("kiexpert/wkappbot-sdk"))).put("_has_next", false)
        }
        assertEquals(usedBefore, used)
        assertEquals(1, public.getJSONArray("repositories").length())
        assertEquals("kiexpert/wkappbot-sdk", public.getJSONArray("repositories").getJSONObject(0).getString("full_name"))
        assertFalse(public.getJSONArray("repositories").getJSONObject(0).has("owner"))

        // Without an owner the list is the paired account's own: the owner gate applies.
        val mine = argv(GitHubAccountReads.LIST_REPOSITORIES, "{}")
        val noOwnerGate = GitHubReadRouter.call(mine, true, false, enrolled("a/b")) { _, _ ->
            fail("no request without the owner connection"); 500 to null
        }
        assertEquals("github_connection_not_paired", noOwnerGate.getString("owner_error"))
        val ownUsed = mutableListOf<String>()
        val own = GitHubReadRouter.call(mine, true, true, enrolled("a/b", ownUsed)) { path, t ->
            assertEquals("fixture-token", t); assertEquals("/user/repos?per_page=100&page=1", path)
            200 to JSONObject().put("_items", JSONArray().put(repo("a/b"))).put("_has_next", false)
        }
        assertEquals(listOf("a/b"), ownUsed); assertEquals(1, own.getInt("returned_count"))
    }

    @Test fun collaboratorPermissionUsesOnlyTheEnrolledRepository() {
        val a = argv(GitHubAccountReads.COLLABORATOR_PERMISSION, """{"repository_full_name":"a/private","username":"alice"}""")
        val seen = mutableListOf<Pair<String, String?>>()
        val out = GitHubReadRouter.call(a, true, true, enrolled("a/private")) { path, token ->
            seen += path to token
            200 to JSONObject().put("permission", "read").put("user", JSONObject().put("login", "alice").put("id", 3))
        }
        assertEquals("read", out.getString("permission"))
        assertEquals(listOf("/repos/a/private/collaborators/alice/permission" to "fixture-token"), seen)
        val other = GitHubReadRouter.call(a, true, true, enrolled("a/other")) { _, token ->
            if (token != null) fail("the token is never used for another repository")
            500 to null
        }
        assertEquals("github_no_matching_current_enrollment", other.getString("error"))
        val unpaired = GitHubReadRouter.call(a, true, false, enrolled("a/private")) { _, token ->
            if (token != null) fail("no token when unpaired")
            500 to null
        }
        assertEquals("github_repository_required", unpaired.getString("error"))
        assertEquals("github_connection_not_paired", unpaired.getString("owner_error"))
        assertEquals("github_owner_access_not_in_this_build",
            GitHubReadRouter.call(a, false, true, enrolled("a/private")) { _, _ -> 500 to null }.getString("owner_error"))
        val bare = GitHubReadRouter.call(a, true, true, noEnrollment) { _, _ -> 500 to null }
        assertEquals("github_no_matching_current_enrollment", bare.getString("error"))
        val missing = GitHubReadRouter.call(a, true, true, enrolled("a/private")) { _, _ -> 404 to null }
        assertEquals("github_not_found_or_private", missing.getString("error")); assertEquals(404, missing.getInt("http_status"))
        assertFalse(missing.has("owner_error"))
    }

    @Test fun aNamedTokenConnectionGetsNoAccountReadEvenWithTheOwnersGrant() {
        val store = object : OwnerWriteConsent.Store {
            var text: String? = null
            override fun read() = text
            override fun write(json: String): Boolean { text = json; return true }
        }
        val consent = OwnerWriteConsent(store)
        val named = OwnerAsk("digest", "claude.ai")
        consent.decide(consent.ask(named.tokenId, named.name).card.id, true)
        val granted = consent.decision(true, false, OwnerWriteConsent.GATEWAY, true, named)
        assertTrue(granted.allowed)
        val phone = consent.decision(true, true, OwnerWriteConsent.GATEWAY, false, null)
        for (name in GitHubAccountReads.names) {
            val argv = GitHubAccountReads.argv(name, JSONObject(if (name == GitHubAccountReads.COLLABORATOR_PERMISSION)
                """{"repository_full_name":"owner/repo","username":"alice"}""" else "{}"))!!
            val refused = GitHubAccountReads.refusal(argv, granted.ask != null)
            assertTrue(name, refused!!.contains("phone sign-in"))
            assertNull(name, GitHubAccountReads.refusal(argv, phone.ask != null))
        }
        assertNull(GitHubAccountReads.refusal(listOf("git", "read", "repo", "{}"), true))
    }
}
