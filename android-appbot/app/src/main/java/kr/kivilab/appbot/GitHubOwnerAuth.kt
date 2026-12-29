package kr.kivilab.appbot

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Explicitly provisioned GitHub App device authorization for a bounded test workspace. */
internal class GitHubOwnerAuth internal constructor(
    private val config: Config,
    private val endpoints: GitHubEndpoints = GitHubEndpoints.DEFAULT,
    private val send: (Request) -> JSONObject = Companion::request,
) {
    data class Config(val clientId: String, val appId: Long, val installationId: Long, val repositories: Set<Long>) {
        companion object {
            fun parse(clientId: String, appId: String, installationId: String, repos: String): Config? {
                if (!clientId.matches(Regex("[A-Za-z0-9.]{6,64}"))) return null
                val app = appId.toLongOrNull()?.takeIf { it > 0 } ?: return null
                val installation = installationId.toLongOrNull()?.takeIf { it > 0 } ?: return null
                val ids = repos.split(',').map { it.toLongOrNull()?.takeIf { n -> n > 0 } ?: return null }
                if (ids.size !in 1..24 || ids.toSet().size != ids.size) return null
                return Config(clientId, app, installation, ids.toSet())
            }
        }
    }

    // Not data classes: no generated toString() prints temporary secrets or access tokens.
    class Challenge(val code: String, internal val deviceCode: String, val lifetime: Long, val interval: Long)
    class Session internal constructor(internal val token: String, val issued: Long, val expires: Long)
    sealed interface Poll {
        data object Pending : Poll
        data object SlowDown : Poll
        data object Denied : Poll
        data object Expired : Poll
        class Granted(val session: Session) : Poll
    }
    data class Repo(val id: Long, val fullName: String)

    fun start(): Challenge {
        val row = send(form("${endpoints.web}/login/device/code", "client_id" to config.clientId))
        val verification = row.optString("verification_uri")
        check(verification == endpoints.verifyUrl) { "GitHub returned an unexpected verification address" }
        val code = row.optString("user_code")
        val device = row.optString("device_code")
        val expires = row.optLong("expires_in")
        val interval = row.optLong("interval")
        check(code.matches(Regex("[A-Z0-9]{4}-[A-Z0-9]{4}")) &&
            device.matches(Regex("[A-Za-z0-9_]{20,180}")) && expires in 30..900 && interval in 1..60)
        return Challenge(code, device, expires, interval.coerceAtLeast(5))
    }

    fun poll(challenge: Challenge): Poll {
        val row = send(form("${endpoints.web}/login/oauth/access_token", "client_id" to config.clientId,
            "device_code" to challenge.deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))
        return when (row.optString("error")) {
            "authorization_pending" -> Poll.Pending
            "slow_down" -> Poll.SlowDown
            "access_denied" -> Poll.Denied
            "expired_token" -> Poll.Expired
            "" -> {
                val token = row.optString("access_token")
                val lifetime = row.optLong("expires_in")
                check(isUserToken(token) && lifetime in 60..28_800 &&
                    row.optString("token_type").equals("bearer", true) && row.optString("scope").isEmpty()) {
                    "GitHub did not return a fine-grained, expiring app user token"
                }
                // Device reauthorization is intentional; refresh tokens need not be stored.
                val now = System.currentTimeMillis()
                Poll.Granted(Session(token, now, now + lifetime * 1000L))
            }
            else -> error("GitHub authorization could not be completed")
        }
    }

    fun repositories(session: Session): List<Repo> = repositoriesFor(session.token)

    fun repositoriesFor(token: String): List<Repo> {
        check(isUserToken(token))
        val installs = rows(send(get("user/installations?per_page=100", token)), "installations")
        val install = installs.singleOrNull { it.optLong("id") == config.installationId } ?: return emptyList()
        val perms = install.optJSONObject("permissions") ?: return emptyList()
        if (install.optLong("app_id") != config.appId || install.optString("repository_selection") != "selected" ||
            !install.has("suspended_at") || !install.isNull("suspended_at") ||
            perms.optString("contents") != "write" || perms.optString("metadata") != "read" ||
            perms.keys().asSequence().any { it !in setOf("contents", "metadata") }) return emptyList()
        val rows = rows(send(get("user/installations/${config.installationId}/repositories?per_page=100", token)),
            "repositories")
        return rows.mapNotNull { row ->
            val id = row.optLong("id")
            val name = row.optString("full_name")
            if (id in config.repositories && isRepoName(name) && row.optString("default_branch") == "main" &&
                row.opt("archived") == false && row.opt("disabled") == false &&
                row.optJSONObject("permissions")?.opt("push") == true) Repo(id, name) else null
        }.also { valid -> check(valid.map { it.id }.toSet().size == valid.size) }.sortedBy { it.fullName }
    }

    fun canUse(token: String, repo: Repo): Boolean = repositoriesFor(token).contains(repo)

    private fun rows(value: JSONObject, key: String): List<JSONObject> {
        val result: JSONArray = value.getJSONArray(key)
        check(value.optInt("total_count", -1) == result.length() && result.length() <= 100) {
            "GitHub returned an incomplete installation or repository list"
        }
        return (0 until result.length()).map(result::getJSONObject)
    }

    private fun get(path: String, token: String): Request = Request.Builder().url("${endpoints.api}/$path")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("Authorization", "Bearer $token").get().build()

    private fun form(url: String, vararg values: Pair<String, String>): Request {
        val body = FormBody.Builder().apply { values.forEach { (k, v) -> add(k, v) } }.build()
        return Request.Builder().url(url).header("Accept", "application/json").post(body).build()
    }

    companion object {
        const val VERIFY_URL = "https://github.com/login/device"
        private const val MAX = 1_048_576L
        private val repoName = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9](?:[A-Za-z0-9_-]{0,78}[A-Za-z0-9])?")
        private val userToken = Regex("ghu_[A-Za-z0-9_]{20,240}")
        internal fun isUserToken(value: String): Boolean = userToken.matches(value)
        internal fun isRepoName(value: String): Boolean = repoName.matches(value)
        internal fun isCurrent(issued: Long, expires: Long, now: Long): Boolean =
            issued > 0 && expires > issued && expires - issued <= 28_800_000L && now in issued until expires

        private val client = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(4, TimeUnit.SECONDS).callTimeout(7, TimeUnit.SECONDS).build()

        private fun request(request: Request): JSONObject {
            return client.newCall(request).execute().use { response ->
                if (response.code == 429 || response.code >= 500) throw GitHubUnavailable()
                if (!response.isSuccessful) error("GitHub rejected the request")
                val body = checkNotNull(response.body)
                check(body.contentLength() <= MAX)
                val source = body.source()
                check(!source.request(MAX + 1))
                JSONObject(source.readUtf8())
            }
        }
    }
}
