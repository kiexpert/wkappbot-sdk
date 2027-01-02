package kr.kivilab.appbot

import org.json.JSONObject

/** The named github_* tools as one set: schemas, typed MCP arguments to AppBot argv, and the repository-name alias. */
internal object GitHubTools {
    private const val FULL = "repository_full_name"
    private const val SHORT = "repo_full_name"

    fun schemas(): List<JSONObject> = GitHubReadTools.schemas() + GitHubPrSearch.schema() + GitHubExtraReads.schemas() +
        GitHubWriteTools.schemas() + GitHubPendingTools.schemas() + GitHubCoreReads.schemas() + GitHubPrPatches.schemas() +
        GitHubReviewLifecycle.schemas() + GitHubIssueDetails.schemas() + GitHubQueryReads.schemas() + GitHubPublicReads.schemas() +
        GitHubAccountReads.schemas() + GitHubReleaseReads.schemas()

    private val published by lazy {
        schemas().associate { it.getString("name") to it.getJSONObject("inputSchema").optJSONObject("properties") }
    }
    fun owns(name: String) = name in published

    /** Accepts either repository-name spelling and renames it to the one the tool publishes; null when the two disagree. */
    internal fun alias(name: String, a: JSONObject): JSONObject? {
        val props = published[name] ?: return a
        val key = listOf(FULL, SHORT).firstOrNull(props::has) ?: return a
        val other = if (key == FULL) SHORT else FULL
        if (!a.has(other)) return a
        val out = JSONObject(a.toString())
        val value = out.remove(other)!!
        if (out.has(key)) return out.takeIf { it.get(key).toString() == value.toString() }
        return out.put(key, value)
    }

    fun argv(name: String, args: JSONObject): List<String>? {
        val a = alias(name, args) ?: return null
        return when (name) {
            GitHubPrSearch.NAME -> GitHubPrSearch.argv(a)
            GitHubIssueDetails.NAME -> GitHubIssueDetails.argv(a)
            in GitHubReadTools.names -> GitHubReadTools.argv(name, a)
            in GitHubExtraReads.specs -> GitHubExtraReads.argv(name, a)
            in GitHubReviewLifecycle.names -> GitHubReviewLifecycle.argv(name, a)
            in GitHubPrPatches.names -> GitHubPrPatches.argv(name, a)
            in GitHubCoreReads.names -> GitHubCoreReads.argv(name, a)
            in GitHubQueryReads.names -> GitHubQueryReads.argv(name, a)
            in GitHubPublicReads.names -> GitHubPublicReads.argv(name, a)
            in GitHubAccountReads.names -> GitHubAccountReads.argv(name, a)
            in GitHubReleaseReads.names -> GitHubReleaseReads.argv(name, a)
            in GitHubPendingTools.names -> GitHubPendingTools.argv(name)
            in GitHubWriteTools.names -> GitHubWriteTools.argv(name, a)
            else -> null
        }
    }
}
