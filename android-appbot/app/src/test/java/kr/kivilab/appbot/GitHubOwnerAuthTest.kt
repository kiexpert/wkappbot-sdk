package kr.kivilab.appbot

import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class GitHubOwnerAuthTest {
    private val config = requireNotNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "33,44"))
    private val validToken = "ghu_" + "T".repeat(32)
    private val codes = """{"verification_uri":"https://github.com/login/device","user_code":"ABC1-234D",
        "device_code":"synthetic_device_session_code","expires_in":900,"interval":5}"""
    private val approved = """{"access_token":"$validToken","expires_in":28800,"scope":"","token_type":"bearer"}"""

    @Test fun missingOrUnboundedPublicConfigFailsClosed() {
        assertNull(GitHubOwnerAuth.Config.parse("", "11", "22", "33"))
        assertNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "0", "22", "33"))
        assertNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "33,33"))
        assertNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "*"))
    }

    @Test fun exactHttpsEndpointsAndNoSecretScopesOrRedirectedBrowser() {
        val requests = mutableListOf<Request>()
        val responses = ArrayDeque(listOf(codes, approved))
        val api = GitHubOwnerAuth(config) { req -> requests += req; JSONObject(responses.removeFirst()) }
        val challenge = api.start()
        assertEquals("ABC1-234D", challenge.code)
        assertEquals(5L, challenge.interval)
        assertTrue(api.poll(challenge) is GitHubOwnerAuth.Poll.Granted)
        assertEquals(listOf("https://github.com/login/device/code", "https://github.com/login/oauth/access_token"),
            requests.map { it.url.toString() })
        assertEquals(listOf("client_id"), fields(requests[0]).keys.toList())
        assertEquals(setOf("client_id", "device_code", "grant_type"), fields(requests[1]).keys)
        assertTrue(requests.all { it.header("Authorization") == null && it.method == "POST" })
        val bad = GitHubOwnerAuth(config) { JSONObject(codes.replace("github.com", "github.com.invalid")) }
        assertTrue(runCatching { bad.start() }.isFailure)
    }

    @Test fun aGrantWithNoEndIsKeptAsOneThatNeverEndsAndIsNeverDueForRenewal() {
        val endless = """{"access_token":"$validToken","scope":"","token_type":"bearer"}"""
        val replies = ArrayDeque(listOf(codes, endless))
        val api = GitHubOwnerAuth(config) { JSONObject(replies.removeFirst()) }
        val session = (api.poll(api.start()) as GitHubOwnerAuth.Poll.Granted).session
        assertEquals(GitHubOwnerAuth.NEVER, session.expires)
        val inTenYears = session.issued + 10L * 365 * 86_400_000L
        assertTrue(GitHubOwnerAuth.isCurrent(session.issued, session.expires, inTenYears))
        assertFalse(GitHubOwnerAuth.isCurrent(session.issued, session.expires, session.issued - 1))
        assertFalse(OwnerGitLoginStatus.renewDue(session.expires, inTenYears))
        val renewed = GitHubOwnerAuth(config) { JSONObject(endless) }.renew(refresh) as GitHubOwnerAuth.Renewal.Renewed
        assertEquals(GitHubOwnerAuth.NEVER, renewed.session.expires)
        // Without an end the other checks still hold: another kind of token or a classic scope is refused.
        for (other in listOf(endless.replace("ghu_", "gho_"), endless.replace("\"scope\":\"\"", "\"scope\":\"repo\""))) {
            val bad = ArrayDeque(listOf(codes, other))
            val refusing = GitHubOwnerAuth(config) { JSONObject(bad.removeFirst()) }
            assertTrue(runCatching { refusing.poll(refusing.start()) }.isFailure)
        }
    }

    @Test fun typedPollStatesAndRejectClassicScopesOrAnUnknownLength() {
        fun result(payload: String): Result<GitHubOwnerAuth.Poll> = runCatching {
            val replies = ArrayDeque(listOf(codes, payload))
            val api = GitHubOwnerAuth(config) { JSONObject(replies.removeFirst()) }
            api.poll(api.start())
        }
        assertEquals(GitHubOwnerAuth.Poll.Pending, result("""{"error":"authorization_pending"}""").getOrThrow())
        assertEquals(GitHubOwnerAuth.Poll.SlowDown, result("""{"error":"slow_down"}""").getOrThrow())
        assertEquals(GitHubOwnerAuth.Poll.Denied, result("""{"error":"access_denied"}""").getOrThrow())
        assertEquals(GitHubOwnerAuth.Poll.Expired, result("""{"error":"expired_token"}""").getOrThrow())
        assertTrue(result(approved.replace("ghu_", "gho_")).isFailure)
        assertTrue(result(approved.replace("28800", "0")).isFailure)
        assertTrue(result(approved.replace("28800", "null")).isFailure)
        assertTrue(result(approved.replace("28800", "28801")).isFailure)
        assertTrue(result(approved.replace("\"scope\":\"\"", "\"scope\":\"repo\"")).isFailure)
        assertTrue(result("""{"error":"unexpected", "error_description":"$validToken"}""")
            .exceptionOrNull()!!.message!!.contains(validToken).not())
    }

    @Test fun onlySelectedInstallationAndEnumeratedWritableRepositories() {
        val requests = mutableListOf<Request>()
        val api = GitHubOwnerAuth(config) { req ->
            requests += req
            if (requests.size == 1) install() else reply("repositories", repo(33), repo(44, push = false),
                repo(55), repo(44).put("archived", true))
        }
        assertEquals(listOf(33L, 55L), api.repositoriesFor(validToken).map { it.id }) // no push and archived stay out
        assertEquals(listOf("/user/installations", "/user/installations/22/repositories"), requests.map { it.url.encodedPath })
        assertTrue(requests.all { it.url.host == "api.github.com" && it.header("Authorization") == "Bearer $validToken" })
    }

    @Test fun appMismatchSuspensionReadOnlyContentsAndRenamedRepoAreRejected() {
        listOf(install(appId=99) to GitHubOwnerAuth.Refusal.OTHER_APP,
            install(suspended=true) to GitHubOwnerAuth.Refusal.SUSPENDED,
            install(contents="read") to GitHubOwnerAuth.Refusal.CONTENTS,
            install(metadata=null) to GitHubOwnerAuth.Refusal.METADATA,
            install(selection="other") to GitHubOwnerAuth.Refusal.SELECTION,
            install(id=23) to GitHubOwnerAuth.Refusal.NO_INSTALLATION).forEach { (invalid, why) ->
            val api = GitHubOwnerAuth(config) { invalid }
            val access = api.access(validToken)
            assertTrue(access.repositories.isEmpty())
            assertEquals(why, access.refusal)
            assertFalse(why.screen.contains(validToken))
        }
        val unpinned = ArrayDeque(listOf(install(), reply("repositories", repo(55, push = false))))
        assertEquals(GitHubOwnerAuth.Refusal.NO_REPOSITORY,
            GitHubOwnerAuth(config) { unpinned.removeFirst() }.access(validToken).refusal)
        val replies = ArrayDeque(listOf(install(), reply("repositories", repo(33).put("full_name", "owner/renamed"))))
        val api = GitHubOwnerAuth(config) { replies.removeFirst() }
        assertFalse(api.canUse(validToken, GitHubOwnerAuth.Repo(33, "owner/repo-33")))
        val incomplete = GitHubOwnerAuth(config) { install().put("total_count", 101) }
        assertTrue(runCatching { incomplete.repositoriesFor(validToken) }.isFailure)
    }

    @Test fun threeRepositoriesAreOfferedAnUntickedOrRemovedOneIsRefused() {
        fun listed(vararg ids: Long) = ArrayDeque(listOf(install(), reply("repositories", *ids.map { repo(it) }.toTypedArray())))
        val first = listed(33, 55, 66)
        val offered = GitHubOwnerAuth(config) { first.removeFirst() }.repositoriesFor(validToken)
        assertEquals(listOf(33L, 55L, 66L), offered.map { it.id })
        var n = 0
        val ticked = OwnerGitBindings.EMPTY.enroll(offered.filter { it.id != 66L }.map { it.id to it.fullName }, { "l${++n}" }, { "b${++n}" })
        assertNull(ticked.find("owner/repo-66"))
        assertEquals(2, ticked.entries.size)
        val later = listed(33, 66)
        val api = GitHubOwnerAuth(config) { later.removeFirst() }
        assertFalse(api.canUse(validToken, GitHubOwnerAuth.Repo(55, "owner/repo-55"))) // removed from the installation
        val other = GitHubOwnerAuth(config) { install(id = 23) }
        assertFalse(other.canUse(validToken, GitHubOwnerAuth.Repo(33, "owner/repo-33")))
        val old = OwnerGitBindings.single("owner/repo-33", 33, "work", true, null, "lease")
        assertEquals("work", old.selected()!!.branch)
    }

    @Test fun furtherPermissionsAndAllRepositoriesSignIn() {
        for (installation in listOf(install(extra = true), install(selection = "all", extra = true))) {
            val replies = ArrayDeque(listOf(installation, reply("repositories", repo(33), repo(55), repo(66))))
            val access = GitHubOwnerAuth(config) { replies.removeFirst() }.access(validToken)
            assertEquals(listOf(33L, 55L, 66L), access.repositories.map { it.id })
            assertNull(access.refusal)
            assertEquals("write", access.permissions["actions"])
        }
    }

    @Test fun aLongInstallationListIsPagedToItsEnd() {
        val paths = mutableListOf<String>()
        fun page(ids: LongRange) = reply("repositories", *ids.map { repo(it) }.toTypedArray()).put("total_count", 200)
        val api = GitHubOwnerAuth(config) { req ->
            paths += req.url.toString().substringAfter("api.github.com")
            when (paths.size) { 1 -> install(selection = "all"); 2 -> page(101L..200L); else -> page(1L..100L) }
        }
        assertEquals(200, api.repositoriesFor(validToken).size)
        assertTrue(paths.last().endsWith("per_page=100&page=2"))
        assertEquals(3, paths.size)
        val short = ArrayDeque(listOf(install(), reply("repositories", repo(55)).put("total_count", 2)))
        assertTrue(runCatching { GitHubOwnerAuth(config) { short.removeFirst() }.access(validToken) }.isFailure)
    }

    @Test fun aDeniedWriteNamesTheMissingPermissionOnly() {
        val denied = GitHubWriteTools.error("github_access_denied").put("http_status", 403)
        val rerun = GitHubPermissionNeed.explain(denied, "rerun-job", mapOf("contents" to "write"))
        assertEquals("github_permission_missing", rerun.getString("error"))
        assertEquals("actions: write", rerun.getString("permission"))
        assertEquals(403, rerun.getInt("http_status"))
        assertSame(denied, GitHubPermissionNeed.explain(denied, "rerun-job", mapOf("actions" to "write")))
        assertSame(denied, GitHubPermissionNeed.explain(denied, "comment", mapOf("pull_requests" to "write")))
        assertSame(denied, GitHubPermissionNeed.explain(denied, "pr-merge", emptyMap()))
        val other = GitHubWriteTools.error("github_rate_limited")
        assertSame(other, GitHubPermissionNeed.explain(other, "rerun-job", emptyMap()))
    }

    @Test fun anAccountRepositoryListIsCutToThePinnedIds() {
        val reply = JSONObject().put("repositories", JSONArray().put(repo(33)).put(repo(55))).put("total_count", 2)
        val cut = GitHubPinned.cut(reply, config.repositories)
        assertEquals(1, cut.getJSONArray("repositories").length())
        assertEquals(33, cut.getJSONArray("repositories").getJSONObject(0).getInt("id"))
        assertEquals(1, cut.getInt("total_count"))
        val plain = JSONObject().put("issue", 1)
        assertSame(plain, GitHubPinned.cut(plain, config.repositories))
    }

    @Test fun defaultAppCannotShowAnUnprovisionedGitHubSignIn() {
        assertEquals("", BuildConfig.OWNER_GITHUB_CLIENT)
        assertNull(GitHubOwnerAuth.Config.parse(BuildConfig.OWNER_GITHUB_CLIENT, BuildConfig.OWNER_GITHUB_APP,
            BuildConfig.OWNER_GITHUB_INSTALLATION, BuildConfig.OWNER_GITHUB_REPOSITORIES))
    }

    @Test fun deniedHarnessNeverEntersLoginOrRequestsUi() {
        var loginCalls = 0
        var promptCalls = 0
        val performLogin = { loginCalls++; promptCalls++; "prompt" }
        val refused = OwnerGitCliDispatch.afterHarness("denied", onRefused = { "error" }, execute = performLogin)
        assertEquals("error", refused)
        assertEquals(0, loginCalls)
        assertEquals(0, promptCalls)
        val allowed = OwnerGitCliDispatch.afterHarness(null, onRefused = { "error" }, execute = performLogin)
        assertEquals("prompt", allowed)
        assertEquals(1, loginCalls)
        assertEquals(1, promptCalls)
    }

    @Test fun strictLocalExpiryIncludingClockRollback() {
        assertTrue(GitHubOwnerAuth.isCurrent(1000, 2000, 1999))
        assertFalse(GitHubOwnerAuth.isCurrent(1000, 2000, 2000))
        assertFalse(GitHubOwnerAuth.isCurrent(1000, 2000, 999))
        assertFalse(GitHubOwnerAuth.isCurrent(1000, 99999999, 1001))
    }

    private val refresh = "ghr_" + "R".repeat(24)

    @Test fun aGrantKeepsItsRefreshTokenAndTheLapseGitHubGave() {
        val withRefresh = """{"access_token":"$validToken","expires_in":28800,"scope":"","token_type":"bearer",
            "refresh_token":"$refresh","refresh_token_expires_in":15811200}"""
        val replies = ArrayDeque(listOf(codes, withRefresh))
        val api = GitHubOwnerAuth(config) { JSONObject(replies.removeFirst()) }
        val granted = api.poll(api.start()) as GitHubOwnerAuth.Poll.Granted
        assertEquals(refresh, granted.session.refresh)
        assertTrue(granted.session.refreshExpires - granted.session.issued > 15_000_000_000L)
    }

    @Test fun aGrantWithoutAUsableRefreshTokenKeepsTheOldBehaviour() {
        val replies = ArrayDeque(listOf(codes, approved))
        val api = GitHubOwnerAuth(config) { JSONObject(replies.removeFirst()) }
        val granted = api.poll(api.start()) as GitHubOwnerAuth.Poll.Granted
        assertNull(granted.session.refresh)
        assertEquals(0L, granted.session.refreshExpires)
        val malformed = ArrayDeque(listOf(codes, approved.replace("}", ",\"refresh_token\":\"short\"}")))
        val other = GitHubOwnerAuth(config) { JSONObject(malformed.removeFirst()) }
        assertNull((other.poll(other.start()) as GitHubOwnerAuth.Poll.Granted).session.refresh)
    }

    @Test fun aRenewalSpendsTheRefreshTokenOnceAndReplacesBothValues() {
        val sent = mutableListOf<Request>()
        val newRefresh = "ghr_" + "S".repeat(24)
        val newAccess = "ghu_" + "B".repeat(32)
        val api = GitHubOwnerAuth(config) { req ->
            sent += req
            JSONObject("""{"access_token":"$newAccess","expires_in":28800,"scope":"","token_type":"bearer",
                "refresh_token":"$newRefresh","refresh_token_expires_in":15811200}""")
        }
        val renewed = api.renew(refresh) as GitHubOwnerAuth.Renewal.Renewed
        assertEquals(newAccess, renewed.session.token)
        assertEquals(newRefresh, renewed.session.refresh)
        assertTrue(renewed.session.expires > renewed.session.issued)
        assertEquals("https://github.com/login/oauth/access_token", sent.single().url.toString())
        assertEquals("POST", sent.single().method)
        // No client secret: a device-flow token refreshes with the client id alone.
        assertEquals(mapOf("client_id" to "Iv1.synthetic", "grant_type" to "refresh_token", "refresh_token" to refresh),
            fields(sent.single()))
        assertNull(sent.single().header("Authorization"))
    }

    @Test fun aNetworkFailureOrGitHubUnavailableKeepsTheSignIn() {
        assertEquals(GitHubOwnerAuth.Renewal.Unavailable, GitHubOwnerAuth(config) { throw IOException("reset by peer") }.renew(refresh))
        assertEquals(GitHubOwnerAuth.Renewal.Unavailable, GitHubOwnerAuth(config) { throw GitHubUnavailable() }.renew(refresh))
        assertEquals(GitHubOwnerAuth.Renewal.Unavailable, GitHubOwnerAuth(config) { JSONObject() }.renew(refresh))
        assertEquals(GitHubOwnerAuth.Renewal.Unavailable,
            GitHubOwnerAuth(config) { JSONObject("""{"error":"temporarily_unavailable"}""") }.renew(refresh))
    }

    @Test fun onlyANamedRefusalIsRefusedAndAMalformedReplyIsUnavailable() {
        assertEquals(GitHubOwnerAuth.Renewal.Refused,
            GitHubOwnerAuth(config) { JSONObject("""{"error":"bad_refresh_token"}""") }.renew(refresh))
        assertEquals(GitHubOwnerAuth.Renewal.Unavailable,
            GitHubOwnerAuth(config) { JSONObject(approved.replace("ghu_", "gho_")) }.renew(refresh))
    }

    @Test fun aTokenErrorBodySentWithHttp400IsReadAsADeadRefreshTokenAndRefused() {
        // GitHub answers a dead refresh token with HTTP 400 and a JSON error body, not a 200.
        val dead = GitHubOwnerAuth.reply(400, """{"error":"bad_refresh_token","error_description":"The refresh token passed is incorrect or expired."}""")
        assertEquals("bad_refresh_token", dead.getString("error"))
        assertEquals(GitHubOwnerAuth.Renewal.Refused, GitHubOwnerAuth(config) { dead }.renew(refresh))
        assertEquals("invalid_grant", GitHubOwnerAuth.reply(401, """{"error":"invalid_grant"}""").getString("error"))
        assertEquals(validToken, GitHubOwnerAuth.reply(200, approved).getString("access_token"))
        // A temporary GitHub fault still keeps the sign-in; a refusal without an error body does not name a dead token.
        assertEquals(GitHubOwnerAuth.Renewal.Unavailable, GitHubOwnerAuth(config) {
            GitHubOwnerAuth.reply(503, "<html>unavailable</html>")
        }.renew(refresh))
        assertTrue(runCatching { GitHubOwnerAuth.reply(429, "<html>slow down</html>") }.exceptionOrNull() is GitHubUnavailable)
        for (code in listOf(400, 401, 403)) {
            assertTrue(GitHubOwnerAuth(config) { GitHubOwnerAuth.reply(code, """{"message":"nope"}""") }.renew(refresh)
                is GitHubOwnerAuth.Renewal.Unavailable)
            // A 403 is never an OAuth refusal even when its body looks like one; a null error is not an error code.
            val expected = if (code == 403) GitHubOwnerAuth.Renewal.Unavailable else GitHubOwnerAuth.Renewal.Refused
            assertEquals(expected,
                GitHubOwnerAuth(config) { GitHubOwnerAuth.reply(code, """{"error":"bad_refresh_token"}""") }.renew(refresh))
            assertEquals(GitHubOwnerAuth.Renewal.Unavailable,
                GitHubOwnerAuth(config) { GitHubOwnerAuth.reply(code, """{"error":null}""") }.renew(refresh))
            val failed = runCatching { GitHubOwnerAuth.reply(code, "not json $refresh $validToken") }
            assertTrue(failed.isFailure)
            assertFalse(failed.exceptionOrNull()!!.message.orEmpty().contains(validToken) ||
                failed.exceptionOrNull()!!.message.orEmpty().contains(refresh))
        }
        val unreadable = runCatching { GitHubOwnerAuth.reply(200, "not json $validToken") }
        assertTrue(unreadable.isFailure)
        assertFalse(unreadable.exceptionOrNull()!!.message.orEmpty().contains(validToken))
    }

    @Test fun aRenewalNeverPrintsTheRefreshOrAccessToken() {
        val refused = GitHubOwnerAuth(config) {
            JSONObject("""{"error":"bad_refresh_token","error_description":"$refresh $validToken"}""")
        }.renew(refresh)
        assertFalse(refused.toString().contains(refresh))
        val failed = runCatching { GitHubOwnerAuth(config) { throw IOException("reset $refresh") }.renew(refresh) }
        assertTrue(failed.isSuccess) // a renewal never throws: the caller keeps the sign-in
        val renewed = GitHubOwnerAuth(config) {
            JSONObject("""{"access_token":"$validToken","expires_in":28800,"scope":"","token_type":"bearer",
                "refresh_token":"$refresh","refresh_token_expires_in":1000}""")
        }.renew(refresh) as GitHubOwnerAuth.Renewal.Renewed
        assertFalse(renewed.session.toString().contains(validToken))
        assertFalse(renewed.session.toString().contains(refresh))
    }

    private fun fields(request: Request): Map<String, String> = (request.body as FormBody).let {
        (0 until it.size).associate { n -> it.name(n) to it.value(n) }
    }
    private fun install(appId: Long = 11, selection: String = "selected", extra: Boolean = false,
                        suspended: Boolean = false, contents: String = "write", metadata: String? = "read",
                        id: Long = 22): JSONObject = reply("installations",
        JSONObject().put("id", id).put("app_id", appId).put("repository_selection", selection)
            .put("suspended_at", if (suspended) "2026-12-11" else JSONObject.NULL)
            .put("permissions", JSONObject().put("contents", contents).apply {
                metadata?.let { put("metadata", it) }
                if (extra) listOf("actions", "issues", "pull_requests", "administration", "workflows").forEach { put(it, "write") }
            }))
    private fun repo(id: Long, push: Boolean = true) = JSONObject().put("id", id).put("full_name", "owner/repo-$id")
        .put("default_branch", "main").put("archived", false).put("disabled", false)
        .put("permissions", JSONObject().put("push", push))
    private fun reply(key: String, vararg values: JSONObject) = JSONObject().put("total_count", values.size)
        .put(key, JSONArray(values.toList()))
}
