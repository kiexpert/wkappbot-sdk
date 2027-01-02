package kr.kivilab.appbot

import org.json.JSONObject

/** Every GitHub read argv: anonymous first, then the same matching-enrollment fallback for a paired owner connection. */
internal object GitHubReadRouter {
    /** The phone's enrollment gate. [read] runs [run] only for the exact enrolled repository. */
    interface Owner {
        fun read(repo: String, run: (String) -> JSONObject): JSONObject
        fun issue(query: GitHubIssueDetails.Query): JSONObject
        fun enrolledRepository(): String?
    }

    private const val LIMIT = 16 * 1024 * 1024
    private val http: (String, String?) -> Pair<Int, JSONObject?> =
        { path, token -> PublicSdkActions.getJson(path, LIMIT, allowArray = true, token = token, deadlineMs = 8000) }
    /** Search answers 422, not 404, for a repository the caller may not see. */
    private val searchRefusals = setOf(401, 403, 404, 422)

    fun owns(a: List<String>) = GitHubPrPatches.owns(a) || GitHubIssueDetails.owns(a) || GitHubCoreReads.owns(a) ||
        GitHubPrSearch.owns(a) || GitHubQueryReads.owns(a) || GitHubReadTools.owns(a) || GitHubExtraReads.owns(a) ||
        GitHubPublicReads.owns(a) || GitHubAccountReads.owns(a) || GitHubReleaseReads.owns(a)

    fun isLog(a: List<String>) = GitHubCoreReads.owns(a) && GitHubCoreReads.parse(a)?.isLog == true

    fun call(a: List<String>, release: Boolean, paired: Boolean, owner: Owner,
             fetch: (String, String?) -> Pair<Int, JSONObject?> = http): JSONObject {
        val invalid = GitHubCoreReads.err("invalid_arguments")
        fun resolve(public: JSONObject, repo: String?, statuses: Set<Int> = setOf(401, 403, 404), run: (String) -> JSONObject) =
            GitHubAccess.resolve(public, release, paired, repo?.let { r -> { owner.read(r, run) } }, statuses)
        val anonymous: (String) -> Pair<Int, JSONObject?> = { fetch(it, null) }
        fun signed(token: String): (String) -> Pair<Int, JSONObject?> = { fetch(it, token) }
        return when {
            GitHubPrPatches.owns(a) -> GitHubPrPatches.parse(a)?.let { q ->
                resolve(GitHubPrPatches.call(q), q.repo) { GitHubPrPatches.call(q, it) }
            } ?: invalid
            GitHubIssueDetails.owns(a) -> GitHubIssueDetails.parse(a)?.let { q ->
                GitHubAccess.resolve(GitHubIssueDetails.call(q), release, paired, { owner.issue(q) })
            } ?: invalid
            GitHubCoreReads.owns(a) -> GitHubCoreReads.parse(a)?.let { t ->
                GitHubAccess.explainLogs(resolve(GitHubCoreReads.call(t), t.repo) { GitHubCoreReads.call(t, it) })
            } ?: invalid
            GitHubPrSearch.owns(a) -> GitHubPrSearch.route(a)?.let { r ->
                resolve(GitHubPrSearch.call(a, anonymous), r.repo, searchRefusals) { GitHubPrSearch.call(a, signed(it)) }
            } ?: invalid
            GitHubQueryReads.owns(a) -> GitHubQueryReads.parse(a)?.let { q ->
                // list_recent_issues has no repository argument of its own: only a paired caller gets the enrolled one.
                if (q.verb == GitHubQueryReads.RECENT && q.repo == null) {
                    val repo = if (release && paired) owner.enrolledRepository() else null
                    if (repo != null) owner.read(repo) { GitHubQueryReads.call(q.copy(repo = repo), signed(it)) }
                    else GitHubAccess.resolve(GitHubCoreReads.err("github_repository_required").put("http_status", 401),
                        release, paired, { GitHubCoreReads.err("github_no_matching_current_enrollment") })
                } else resolve(GitHubQueryReads.call(q, anonymous), q.ownerRepo,
                    if (q.isSearch) searchRefusals else setOf(401, 403, 404)) { GitHubQueryReads.call(q, signed(it)) }
            } ?: invalid
            GitHubPublicReads.owns(a) -> GitHubPublicReads.parse(a)?.let { q ->
                resolve(GitHubPublicReads.call(q, anonymous), q.repo,
                    if (q.verb == "search-repositories") searchRefusals else setOf(401, 403, 404)) { GitHubPublicReads.call(q, signed(it)) }
            } ?: invalid
            GitHubAccountReads.owns(a) -> GitHubAccountReads.parse(a)?.let { q ->
                // Account reads and the collaborator permission read are answered only with the paired owner credential,
                // released through the binding of the one enrolled repository (q.ownerRepo when the call names it).
                if (q.ownerOnly || q.ownerRepo != null) {
                    val repo = if (release && paired) (q.ownerRepo ?: owner.enrolledRepository()) else null
                    if (repo != null) owner.read(repo) { GitHubAccountReads.call(q, signed(it)) }
                    else GitHubAccess.resolve(GitHubCoreReads.err("github_repository_required").put("http_status", 401),
                        release, paired, { GitHubCoreReads.err("github_no_matching_current_enrollment") })
                } else GitHubAccountReads.call(q, anonymous) // public /users/{owner}/repos: no credential
            } ?: invalid
            GitHubReadTools.owns(a) -> resolve(GitHubReadTools.call(a, anonymous), a.getOrNull(3)) { GitHubReadTools.call(a, signed(it)) }
            GitHubReleaseReads.owns(a) -> GitHubReleaseReads.parse(a)?.let { q ->
                resolve(GitHubReleaseReads.call(q, anonymous), q.repo) { GitHubReleaseReads.call(q, signed(it)) }
            } ?: invalid
            else -> resolve(GitHubExtraReads.call(a, anonymous), a.getOrNull(3)) { GitHubExtraReads.call(a, signed(it)) }
        }
    }
}
