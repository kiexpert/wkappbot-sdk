package kr.kivilab.appbot

import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubOwnerAuthTest {
    private val config = requireNotNull(GitHubOwnerAuth.Config.parse("Iv1.synthetic", "11", "22", "33,44"))
    private val validToken = "ghu_" + "T".repeat(32)
    private val codes = """{"verification_uri":"https://github.com/login/device","user_code":"ABC1-234D",
        "device_code":"synthetic_device_session_code","expires_in":900,"interval":5}"""
    private val oldAccess = "ghu_" + "O".repeat(32)
    private val oldRefresh = "ghr_" + "R".repeat(32)
    private val newRefresh = "ghr_" + "N".repeat(32)
    private val approved = """{"access_token":"$validToken","expires_in":28800,"refresh_token":"$newRefresh","refresh_token_expires_in":15897600,"scope":"","token_type":"bearer"}"""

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

    @Test fun typedPollStatesAndRejectClassicScopesOrNonExpiringToken() {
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
        assertEquals(listOf(GitHubOwnerAuth.Repo(33, "owner/repo-33")), api.repositoriesFor(validToken))
        assertEquals(listOf("/user/installations", "/user/installations/22/repositories"), requests.map { it.url.encodedPath })
        assertTrue(requests.all { it.url.host == "api.github.com" && it.header("Authorization") == "Bearer $validToken" })
    }

    @Test fun appMismatchBroadInstallationExtraPermissionsAndRenamedRepoAreRejected() {
        listOf(install(appId=99), install(selection="all"),
            install(extra=true), install(suspended=true)).forEach { invalid ->
            val api = GitHubOwnerAuth(config) { invalid }
            assertTrue(api.repositoriesFor(validToken).isEmpty())
        }
        val replies = ArrayDeque(listOf(install(), reply("repositories", repo(33).put("full_name", "owner/renamed"))))
        val api = GitHubOwnerAuth(config) { replies.removeFirst() }
        assertFalse(api.canUse(validToken, GitHubOwnerAuth.Repo(33, "owner/repo-33")))
        val incomplete = GitHubOwnerAuth(config) { install().put("total_count", 101) }
        assertTrue(runCatching { incomplete.repositoriesFor(validToken) }.isFailure)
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

    @Test fun deviceRefreshPostRotatesPairWithoutClientSecret() {
        val api = GitHubOwnerAuth(config) { request ->
            assertEquals("https://github.com/login/oauth/access_token", request.url.toString())
            assertEquals("POST", request.method)
            assertNull(request.header("Authorization"))
            assertEquals(mapOf("client_id" to config.clientId, "grant_type" to "refresh_token",
                "refresh_token" to oldRefresh), fields(request))
            JSONObject(approved)
        }
        val pair = (api.refresh(oldRefresh, oldAccess) as GitHubOwnerAuth.Refresh.Rotated).session
        assertEquals(validToken, pair.token)
        assertEquals(newRefresh, pair.refresh)
        assertFalse(pair.toString().contains(newRefresh))
    }

    @Test fun onlyProviderBadRefreshIsTerminal() {
        fun refresh(payload: String) = GitHubOwnerAuth(config) { JSONObject(payload) }.refresh(oldRefresh, oldAccess)
        assertSame(GitHubOwnerAuth.Refresh.Reauthorize, refresh("""{"error":"bad_refresh_token"}"""))
        assertSame(GitHubOwnerAuth.Refresh.TemporaryFailure, refresh("""{"error":"slow_down"}"""))
        assertSame(GitHubOwnerAuth.Refresh.TemporaryFailure, refresh(approved.replace(newRefresh, oldRefresh)))
        assertSame(GitHubOwnerAuth.Refresh.TemporaryFailure, refresh(approved.replace(validToken, oldAccess)))
        assertSame(GitHubOwnerAuth.Refresh.TemporaryFailure, refresh(approved.replace(newRefresh, "")))
        assertSame(GitHubOwnerAuth.Refresh.TemporaryFailure, GitHubOwnerAuth(config) {
            throw java.io.IOException("synthetic transport failure")
        }.refresh(oldRefresh, oldAccess))
    }

    private fun fields(request: Request): Map<String, String> = (request.body as FormBody).let {
        (0 until it.size).associate { n -> it.name(n) to it.value(n) }
    }
    private fun install(appId: Long = 11, selection: String = "selected", extra: Boolean = false,
                        suspended: Boolean = false): JSONObject = reply("installations",
        JSONObject().put("id", 22).put("app_id", appId).put("repository_selection", selection)
            .put("suspended_at", if (suspended) "2026-12-11" else JSONObject.NULL)
            .put("permissions", JSONObject().put("contents", "write").put("metadata", "read").apply {
                if (extra) put("administration", "write")
            }))
    private fun repo(id: Long, push: Boolean = true) = JSONObject().put("id", id).put("full_name", "owner/repo-$id")
        .put("default_branch", "main").put("archived", false).put("disabled", false)
        .put("permissions", JSONObject().put("push", push))
    private fun reply(key: String, vararg values: JSONObject) = JSONObject().put("total_count", values.size)
        .put(key, JSONArray(values.toList()))
}
