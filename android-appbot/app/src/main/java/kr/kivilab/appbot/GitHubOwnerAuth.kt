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
    class Session internal constructor(internal val token: String, val issued: Long, val expires: Long,
                                       internal val refresh: String? = null, internal val refreshExpires: Long = 0)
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
                val now = System.currentTimeMillis()
                val ends = endOf(row, now)
                check(isUserToken(token) && ends > 0 &&
                    row.optString("token_type").equals("bearer", true) && row.optString("scope").isEmpty()) {
                    "GitHub did not return a fine-grained app user token"
                }
                val (refresh, refreshExpires) = refreshOf(row, now)
                Poll.Granted(Session(token, now, ends, refresh, refreshExpires))
            }
            else -> error("GitHub authorization could not be completed")
        }
    }

    /** What one renewal of a saved sign-in came to. Only [Refused] asks the owner again; [Unavailable] keeps the saved sign-in. */
    sealed interface Renewal {
        class Renewed(val session: Session) : Renewal
        data object Refused : Renewal
        data object Unavailable : Renewal
    }

    /**
     * Spends [refresh] once for a new access token and a new refresh token. No client secret is sent: GitHub asks for one
     * only when the user token came from the web flow, and this app's token comes from the device flow.
     * A GitHub error reply that names a dead refresh token is [Renewal.Refused]. Everything else, a network failure,
     * GitHub 429 or 5xx, or a reply that is not an app user token, is [Renewal.Unavailable].
     */
    fun renew(refresh: String): Renewal {
        val row = try {
            send(form("${endpoints.web}/login/oauth/access_token", "client_id" to config.clientId,
                "grant_type" to "refresh_token", "refresh_token" to refresh))
        } catch (_: Exception) {
            return Renewal.Unavailable
        }
        if (row.has("error")) return if (row.optString("error") in REFUSALS) Renewal.Refused else Renewal.Unavailable
        val token = row.optString("access_token")
        if (token.isEmpty()) return Renewal.Unavailable
        val now = System.currentTimeMillis()
        val ends = endOf(row, now)
        if (!isUserToken(token) || ends <= 0 ||
            !row.optString("token_type").equals("bearer", true) || row.optString("scope").isNotEmpty()) return Renewal.Unavailable
        val (next, nextExpires) = refreshOf(row, now)
        return Renewal.Renewed(Session(token, now, ends, next, nextExpires))
    }

    /**
     * When the access token ends: [NEVER] when GitHub names no `expires_in`, which is what it sends once the GitHub App's
     * own setting "User-to-server token expiration" is opted out. 0 when the length it names is not one this app takes.
     */
    private fun endOf(row: JSONObject, now: Long): Long {
        if (!row.has("expires_in")) return NEVER
        val seconds = row.optLong("expires_in")
        return if (seconds in 60L..28_800L) now + seconds * 1000L else 0L
    }

    /** The refresh token and its lapse time when GitHub sent a well-formed one; a lapse of 0 means GitHub did not say. */
    private fun refreshOf(row: JSONObject, now: Long): Pair<String?, Long> {
        val refresh = row.optString("refresh_token")
        if (!isRefreshToken(refresh)) return null to 0L
        val seconds = row.optLong("refresh_token_expires_in")
        return refresh to (if (seconds in 1L..MAX_REFRESH_SECONDS) now + seconds * 1000L else 0L)
    }

    /** Which check left the list empty. [screen] is what the owner reads; neither names a token or a permission list. */
    enum class Refusal(val code: String, val screen: String) {
        NO_INSTALLATION("installation_not_found", "GitHub App이 설치되어 있지 않아요."),
        OTHER_APP("installation_of_another_app", "다른 GitHub App의 설치예요."),
        SUSPENDED("installation_suspended", "GitHub App 설치가 정지되어 있어요."),
        SELECTION("repository_selection_unknown", "GitHub App의 저장소 선택 방식을 알 수 없어요."),
        CONTENTS("contents_not_write", "GitHub App에 Contents 쓰기 권한이 필요해요."),
        METADATA("metadata_not_read", "GitHub App에 Metadata 읽기 권한이 필요해요."),
        NO_REPOSITORY("no_allowed_repository", "설치된 저장소 중 쓸 수 있는 것이 없어요.")
    }

    /** [permissions] is what the installation was granted, kept to name a missing one; [refusal] is null when a repository is usable. */
    class Access(val repositories: List<Repo>, val permissions: Map<String, String>, val refusal: Refusal?)

    fun repositories(session: Session): List<Repo> = repositoriesFor(session.token)

    fun access(session: Session): Access = access(session.token)

    fun repositoriesFor(token: String): List<Repo> = access(token).repositories

    /**
     * Further permissions the owner granted, and an installation on all repositories, are accepted. The boundary is the
     * pinned app and installation here, then the repositories the owner leaves ticked; what the app can do stays its
     * own fixed verbs.
     */
    fun access(token: String): Access {
        check(isUserToken(token))
        fun refused(why: Refusal) = Access(emptyList(), emptyMap(), why)
        val installs = rows(send(get("user/installations?per_page=100", token)), "installations")
        val install = installs.singleOrNull { it.optLong("id") == config.installationId } ?: return refused(Refusal.NO_INSTALLATION)
        if (install.optLong("app_id") != config.appId) return refused(Refusal.OTHER_APP)
        if (!install.has("suspended_at") || !install.isNull("suspended_at")) return refused(Refusal.SUSPENDED)
        if (install.optString("repository_selection") !in setOf("selected", "all")) return refused(Refusal.SELECTION)
        val perms = install.optJSONObject("permissions") ?: return refused(Refusal.CONTENTS)
        if (perms.optString("contents") != "write") return refused(Refusal.CONTENTS)
        if (perms.optString("metadata") != "read") return refused(Refusal.METADATA)
        val repos = installationRepositories(token).mapNotNull { row ->
            val id = row.optLong("id")
            val name = row.optString("full_name")
            if (id > 0 && isRepoName(name) && row.optString("default_branch") == "main" &&
                row.opt("archived") == false && row.opt("disabled") == false &&
                row.optJSONObject("permissions")?.opt("push") == true) Repo(id, name) else null
        }.also { valid -> check(valid.map { it.id }.toSet().size == valid.size) }.sortedBy { it.fullName }
        return Access(repos, perms.keys().asSequence().associateWith { perms.optString(it) },
            if (repos.isEmpty()) Refusal.NO_REPOSITORY else null)
    }

    /** Pages to the end of the list; a short or overlong list is an error, not an empty one. */
    private fun installationRepositories(token: String): List<JSONObject> {
        val seen = mutableListOf<JSONObject>()
        for (page in 1..MAX_PAGES) {
            val reply = send(get("user/installations/${config.installationId}/repositories?per_page=100" +
                (if (page == 1) "" else "&page=$page"), token))
            val result = reply.getJSONArray("repositories")
            val total = reply.optInt("total_count", -1)
            check(result.length() <= 100 && total >= 0) { INCOMPLETE }
            for (i in 0 until result.length()) seen += result.getJSONObject(i)
            if (seen.size >= total) return seen
            check(result.length() == 100) { INCOMPLETE }
        }
        error(INCOMPLETE)
    }

    fun canUse(token: String, repo: Repo): Boolean = repositoriesFor(token).contains(repo)

    private fun rows(value: JSONObject, key: String): List<JSONObject> {
        val result: JSONArray = value.getJSONArray(key)
        check(value.optInt("total_count", -1) == result.length() && result.length() <= 100) { INCOMPLETE }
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
        /** The saved end of a sign-in that has none. */
        internal const val NEVER = Long.MAX_VALUE
        private const val MAX = 1_048_576L
        private const val MAX_PAGES = 50
        private const val MAX_REFRESH_SECONDS = 31_536_000L
        /** The errors that say this refresh token will never work again. Any other error keeps the saved sign-in. */
        private val REFUSALS = setOf("bad_refresh_token", "invalid_grant", "incorrect_client_credentials")
        private val refreshToken = Regex("[A-Za-z0-9_.-]{20,300}")
        internal fun isRefreshToken(value: String): Boolean = refreshToken.matches(value)
        private const val INCOMPLETE = "GitHub returned an incomplete installation or repository list"
        private val repoName = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9](?:[A-Za-z0-9_-]{0,78}[A-Za-z0-9])?")
        private val userToken = Regex("ghu_[A-Za-z0-9_]{20,240}")
        internal fun isUserToken(value: String): Boolean = userToken.matches(value)
        internal fun isRepoName(value: String): Boolean = repoName.matches(value)
        internal fun isCurrent(issued: Long, expires: Long, now: Long): Boolean =
            issued > 0 && expires > issued && (expires == NEVER || expires - issued <= 28_800_000L) && now in issued until expires

        private val client = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(4, TimeUnit.SECONDS).callTimeout(7, TimeUnit.SECONDS).build()

        private fun request(request: Request): JSONObject {
            return client.newCall(request).execute().use { response ->
                if (response.code == 429 || response.code >= 500) throw GitHubUnavailable()
                val body = checkNotNull(response.body)
                check(body.contentLength() <= MAX)
                val source = body.source()
                check(!source.request(MAX + 1))
                reply(response.code, source.readUtf8())
            }
        }

        /**
         * The JSON answer for HTTP [code] with [text]. GitHub's OAuth token endpoint names a refused grant
         * (`bad_refresh_token`, `invalid_grant`) in a JSON error body with HTTP 400 or 401; that body is returned so
         * [renew] and [poll] can tell a refusal apart from GitHub being unreachable. Any other refused status is an error.
         */
        internal fun reply(code: Int, text: String): JSONObject {
            if (code == 429 || code >= 500) throw GitHubUnavailable()
            if (code in 200..299) return runCatching { JSONObject(text) }.getOrElse { error("GitHub returned an unreadable reply") }
            if (code == 400 || code == 401) {
                val row = runCatching { JSONObject(text) }.getOrNull()
                if ((row?.opt("error") as? String)?.isNotEmpty() == true) return row
            }
            error("GitHub rejected the request")
        }
    }
}
