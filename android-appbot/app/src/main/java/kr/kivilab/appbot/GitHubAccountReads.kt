package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Account and repository-listing reads: the paired owner's GitHub identity, organizations, accessible repositories,
 * and a collaborator permission level on one repository. Fixed GitHub.com routes built from typed arguments only.
 * The paired owner credential is released only through the enrolled repository binding (GitHubReadRouter).
 */
internal object GitHubAccountReads {
    const val PROFILE = "github_get_profile"
    const val USER_LOGIN = "github_get_user_login"
    const val LIST_REPOSITORIES = "github_list_repositories"
    const val USER_ORGS = "github_list_user_orgs"
    const val USER_ORG_MEMBERSHIPS = "github_list_user_org_memberships"
    const val COLLABORATOR_PERMISSION = "github_get_repo_collaborator_permission"
    val names = setOf(PROFILE, USER_LOGIN, LIST_REPOSITORIES, USER_ORGS, USER_ORG_MEMBERSHIPS, COLLABORATOR_PERMISSION)
    private val verbs = mapOf(PROFILE to "profile", USER_LOGIN to "user-login", LIST_REPOSITORIES to "list-repositories",
        USER_ORGS to "user-orgs", USER_ORG_MEMBERSHIPS to "user-org-memberships",
        COLLABORATOR_PERMISSION to "collaborator-permission")
    private val accountVerbs = setOf("profile", "user-login", "user-orgs", "user-org-memberships")
    private val repo = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
    private val login = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")
    private const val DEFAULT_PAGE_SIZE = 30
    private const val MAX_PAGE_SIZE = 100
    private const val MAX_PAGE_OFFSET = 999
    private val profileFields = listOf("login", "id", "name", "type", "site_admin", "company", "blog", "location",
        "email", "hireable", "bio", "twitter_username", "avatar_url", "html_url", "public_repos", "public_gists",
        "followers", "following", "created_at", "updated_at")

    private fun type(t: String) = JSONObject().put("type", t)
    private fun nullable(t: String) = JSONObject().put("anyOf", JSONArray().put(type(t)).put(type("null")))

    fun schemas(): List<JSONObject> = names.map { name ->
        val props = JSONObject()
        val required = JSONArray()
        when (name) {
            LIST_REPOSITORIES -> props.put("owner", nullable("string"))
                .put("page_offset", type("integer").put("minimum", 0))
                .put("page_size", type("integer").put("minimum", 1).put("maximum", MAX_PAGE_SIZE))
            COLLABORATOR_PERMISSION -> {
                props.put("repository_full_name", type("string")).put("username", type("string"))
                required.put("repository_full_name").put("username")
            }
        }
        val description = when (name) {
            PROFILE -> "Read the profile of the paired owner's authenticated GitHub account (GET /user). Requires the owner GitHub connection."
            USER_LOGIN -> "Return the GitHub login of the paired owner's authenticated account (GET /user)."
            LIST_REPOSITORIES -> "List GitHub repositories. With the paired owner connection and no owner, the authenticated account's accessible repositories (GET /user/repos), which can include the names of private repositories other than the enrolled one; with owner, that account's public repositories (GET /users/{owner}/repos). page_offset is a 0-based page index and page_size is rows per page (1..100). Give either to read one page; omit both to follow pages up to the cap."
            USER_ORGS -> "List the organizations the paired owner's authenticated GitHub account belongs to (GET /user/orgs). Requires the owner GitHub connection."
            USER_ORG_MEMBERSHIPS -> "List the paired owner's organization memberships with role and state (GET /user/memberships/orgs). Requires the owner GitHub connection."
            else -> "Return a user's collaborator permission level on a repository (GET /repos/{repo}/collaborators/{username}/permission). GitHub requires authentication: the paired owner connection must cover the named, enrolled repository."
        }
        JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props)
                .put("required", required).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", true))
    }

    /** A validated read: [verb] names the route; [repo] / [username] belong to the permission read, [owner] selects a public listing. */
    data class Query(val verb: String, val args: JSONObject, val repo: String? = null, val owner: String? = null,
                     val username: String? = null, val pageOffset: Int? = null, val pageSize: Int? = null) {
        /** Reads answered only by the paired owner credential without naming a repository: /user routes and the account's own list. */
        val ownerOnly: Boolean get() = verb in accountVerbs || verb == "list-repositories" && owner == null
        /** The one repository an owner credential may be used for. */
        val ownerRepo: String? get() = if (verb == "collaborator-permission") repo else null
    }

    fun argv(name: String, a: JSONObject): List<String>? {
        val verb = verbs[name] ?: return null
        return listOf("git", "read", verb, a.toString()).takeIf { parse(it) != null }
    }

    /** These read the whole account, more than a named connection's grant (the enrolled repository) covers. */
    fun refusal(a: List<String>, namedConnection: Boolean): String? =
        if (namedConnection && owns(a)) "This account read needs the phone sign-in connection; a named-token connection cannot use it." else null

    fun owns(a: List<String>) = a.take(2) == listOf("git", "read") && a.getOrNull(2) in verbs.values

    private fun int(v: Any?): Int? = when (v) { is Int -> v; is Long -> v.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt(); else -> null }

    fun parse(a: List<String>): Query? {
        if (!owns(a) || a.size != 4 || a[3].length > 4096) return null
        val args = runCatching { JSONObject(a[3]) }.getOrNull() ?: return null
        val verb = a[2]
        args.keys().asSequence().toList().filter(args::isNull).forEach { args.remove(it) }
        val allowed = when (verb) {
            "profile", "user-login", "user-orgs", "user-org-memberships" -> emptySet()
            "list-repositories" -> setOf("owner", "page_offset", "page_size")
            else -> setOf("repository_full_name", "username")
        }
        if (args.keys().asSequence().any { it !in allowed }) return null
        if (verb == "collaborator-permission") {
            val r = args.opt("repository_full_name") as? String ?: return null
            if (!repo.matches(r) || r.substringAfter('/') in setOf(".", "..")) return null
            val user = args.opt("username") as? String ?: return null
            if (!login.matches(user)) return null
            return Query(verb, args, repo = r, username = user)
        }
        if (verb == "list-repositories") {
            val owner = if (args.has("owner")) (args.opt("owner") as? String)?.takeIf { login.matches(it) } ?: return null else null
            val offset = if (args.has("page_offset")) (int(args.opt("page_offset")) ?: return null).takeIf { it in 0..MAX_PAGE_OFFSET } ?: return null else null
            val size = if (args.has("page_size")) (int(args.opt("page_size")) ?: return null).takeIf { it in 1..MAX_PAGE_SIZE } ?: return null else null
            return Query(verb, args, owner = owner, pageOffset = offset, pageSize = size)
        }
        return Query(verb, args)
    }

    fun call(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        fun err(s: String) = GitHubCoreReads.err(s)
        fun failure(status: Int) = err(when (status) {
            401, 403, 429 -> "github_access_denied_or_rate_limited"
            404 -> "github_not_found_or_private"
            in 300..399 -> "github_redirect_refused"
            else -> "github_http_error"
        }).put("http_status", status)
        return try {
            when (q.verb) {
                "profile", "user-login" -> account(q, fetch)
                "list-repositories" -> repositories(q, fetch)
                "user-orgs" -> listed("/user/orgs", "orgs", fetch)
                "user-org-memberships" -> listed("/user/memberships/orgs", "memberships", fetch)
                else -> collaborator(q, fetch)
            }
        } catch (e: GitHubPaging.Failure) { e.status?.let(::failure) ?: err(e.error.orEmpty()) }
          catch (_: IOException) { err("github_network_error") }
          catch (_: org.json.JSONException) { err("github_invalid_response") }
    }

    private fun get(path: String, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val (status, body) = fetch(path)
        if (status != 200) throw GitHubPaging.Failure(null, status)
        return body ?: throw GitHubPaging.Failure("github_invalid_response", null)
    }

    /** GET /user: the login, or the profile trimmed to the account fields. */
    private fun account(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val body = get("/user", fetch)
        val name = body.opt("login") as? String ?: throw GitHubPaging.Failure("github_invalid_response", null)
        if (q.verb == "user-login") return JSONObject().put("login", name).put("id", body.opt("id") ?: JSONObject.NULL)
            .put("display_title", name).put("display_url", body.optString("html_url"))
        val profile = JSONObject()
        profileFields.filter(body::has).forEach { profile.put(it, body.get(it)) }
        return JSONObject().put("profile", profile).put("display_title", body.optString("name").ifEmpty { name })
            .put("display_url", body.optString("html_url"))
    }

    /** GET /user/repos (paired owner) or GET /users/{owner}/repos (public listing of one account). */
    private fun repositories(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val request = if (q.pageOffset != null || q.pageSize != null)
            GitHubPaging.Request((q.pageOffset ?: 0) + 1, q.pageSize ?: DEFAULT_PAGE_SIZE)
        else GitHubPaging.Request(null, null)
        val path = if (q.owner != null) "/users/${q.owner}/repos" else "/user/repos"
        val pages = GitHubPaging.collect(path, "_items", request, fetch)
        return pages.mark(JSONObject().put("repositories", GitHubTrim.rows(pages.rows)))
    }

    private fun listed(path: String, key: String, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val pages = GitHubPaging.collect(path, "_items", GitHubPaging.Request(null, null), fetch)
        return pages.mark(JSONObject().put(key, GitHubTrim.rows(pages.rows)))
    }

    private fun collaborator(q: Query, fetch: (String) -> Pair<Int, JSONObject?>): JSONObject {
        val body = get("/repos/${q.repo}/collaborators/${q.username}/permission", fetch)
        val permission = body.opt("permission") as? String ?: throw GitHubPaging.Failure("github_invalid_response", null)
        val out = JSONObject().put("permission", permission).put("repository_full_name", q.repo).put("username", q.username)
        body.opt("role_name")?.let { out.put("role_name", it) }
        body.optJSONObject("user")?.let { out.put("user", GitHubTrim.row(it)) }
        return out
    }
}
