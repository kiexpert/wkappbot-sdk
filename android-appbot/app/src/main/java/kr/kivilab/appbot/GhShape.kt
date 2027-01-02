package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Every GitHub write of the app written as the `gh` command that means the same, so the harness judges one shape, and
 * the same commands read back from a typed `gh`. No network and no Android types: the JVM host compiles this file.
 */
internal object GhShape {
    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** `gh api` for a write: the real route, method and body, never cut. */
    fun line(method: String, route: String, body: JSONObject): String = buildString {
        append("gh api -X ").append(method).append(' ').append(route.removePrefix("/"))
        for (key in body.keys().asSequence().sorted()) {
            val value = body.get(key)
            if (value is JSONArray && value.length() > 0 && (0 until value.length()).all { value.opt(it) is String }) {
                for (i in 0 until value.length()) append(" -f ").append(quote("$key[]=${value.getString(i)}"))
            } else if (value is String) append(" -f ").append(quote("$key=$value"))
            else append(" -F ").append(quote("$key=$value"))
        }
    }

    /** `ready` and `draft` are GraphQL mutations on GitHub. */
    fun lifecycle(verb: String, repo: String, number: Long): String {
        val mutation = if (verb == "ready") "markPullRequestReadyForReview" else "convertPullRequestToDraft"
        return "gh api graphql -f query=${quote("mutation { $mutation }")} -f repository=${quote(repo)} -F number=$number"
    }

    private val SEGMENT = "[A-Za-z0-9_.-]+"
    private val ROUTE = Regex("/?repos/($SEGMENT)/($SEGMENT)/(.+)")

    /**
     * The app's own argv (`git github VERB repo json`, `git pr ready|draft repo number`) for a typed `gh`, or null when
     * the app has no such operation. Only the routes and fields named here exist; no header, file or host flag is read.
     */
    fun typed(argv: List<String>): List<String>? {
        if (argv.firstOrNull() != "gh") return null
        if (argv.getOrNull(1) == "pr" && argv.getOrNull(2) == "ready") return ready(argv.drop(3))
        if (argv.getOrNull(1) != "api") return null
        var method: String? = null
        var route: String? = null
        val fields = JSONObject()
        var i = 2
        while (i < argv.size) {
            when (val word = argv[i]) {
                "-X", "--method" -> method = argv.getOrNull(++i)?.uppercase() ?: return null
                "-f", "--raw-field", "-F", "--field" -> {
                    val pair = argv.getOrNull(++i) ?: return null
                    val at = pair.indexOf('=')
                    if (at < 1) return null
                    var key = pair.substring(0, at)
                    val text = pair.substring(at + 1)
                    val typed = word == "-F" || word == "--field"
                    if (typed && text.startsWith("@")) return null // no file is read
                    val value: Any = if (!typed) text else text.toLongOrNull() ?: text.toBooleanStrictOrNull() ?: text
                    if (key.endsWith("[]")) {
                        key = key.dropLast(2)
                        val list = fields.optJSONArray(key) ?: if (fields.has(key)) return null else JSONArray().also { fields.put(key, it) }
                        list.put(value)
                    } else if (fields.has(key)) return null else fields.put(key, value)
                }
                else -> if (word.startsWith("-") || route != null) return null else route = word
            }
            i++
        }
        val m = ROUTE.matchEntire(route ?: return null) ?: return null
        val repo = m.groupValues[1] + "/" + m.groupValues[2]
        return operation(method ?: if (fields.length() == 0) "GET" else "POST", repo, m.groupValues[3].split('/'), fields)
    }

    private fun ready(rest: List<String>): List<String>? {
        var repo: String? = null
        var number: String? = null
        var verb = "ready"
        var i = 0
        while (i < rest.size) {
            when (val word = rest[i]) {
                "-R", "--repo" -> repo = rest.getOrNull(++i) ?: return null
                "--undo" -> verb = "draft"
                else -> if (number != null || word.toLongOrNull() == null) return null else number = word
            }
            i++
        }
        return listOf("git", "pr", verb, repo ?: return null, number ?: return null)
    }

    private fun operation(method: String, repo: String, path: List<String>, fields: JSONObject): List<String>? {
        fun only(vararg allowed: String) = fields.keys().asSequence().all { it in allowed }
        fun made(verb: String, build: JSONObject.() -> Unit = {}) =
            listOf("git", "github", verb, repo, JSONObject(fields.toString()).apply(build).toString())
        fun id(at: Int) = path.getOrNull(at)?.toLongOrNull()?.takeIf { it > 0 }
        val kind = path[0]
        val n = id(1)
        val tail = path.drop(2).joinToString("/")
        return when {
            kind == "issues" && path.size == 1 && method == "POST" -> made("issue-create")
            kind == "issues" && n != null && tail == "" && method == "PATCH" -> made("issue-update") { put("issue_number", n) }
            kind == "issues" && n != null && tail == "comments" && method == "POST" && only("body") ->
                listOf("git", "github", "comment", repo, JSONObject().put("pr_number", n).put("comment", fields.optString("body")).toString())
            kind == "issues" && n != null && tail == "labels" && method == "POST" && only("labels") &&
                (fields.optJSONArray("labels")?.length() ?: 0) > 0 -> {
                val labels = fields.getJSONArray("labels")
                if (labels.length() == 1) listOf("git", "github", "pr-label", repo, JSONObject().put("pr_number", n).put("label", labels.getString(0)).toString())
                else listOf("git", "github", "issue-labels", repo, JSONObject().put("issue_number", n).put("labels", labels).toString())
            }
            kind == "issues" && n != null && tail.startsWith("labels/") && method == "DELETE" && fields.length() == 0 -> {
                // A path segment decodes `%XX` only: a literal `+` stays `+` (form decoding would turn it into a space).
                val label = runCatching { java.net.URLDecoder.decode(tail.removePrefix("labels/").replace("+", "%2B"), "UTF-8") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                label?.let { name -> made("issue-label-remove") { put("issue_number", n); put("label", name) } }
            }
            kind == "issues" && path.size == 3 && path[1] == "comments" && method == "PATCH" && only("body") -> id(2)?.let { comment ->
                made("comment-update") { remove("body"); put("comment_id", comment); put("comment", fields.optString("body")) }
            }
            kind == "pulls" && n != null && path.size == 5 && path[2] == "comments" && path[4] == "replies" && method == "POST" && only("body") && id(3) != null ->
                made("review-reply") { remove("body"); put("pr_number", n); put("comment_id", id(3)); put("comment", fields.optString("body")) }
            // Review comments are addressed by comment id alone: /pulls/comments/{comment_id}[/reactions/{reaction_id}].
            kind == "pulls" && path.size == 3 && path[1] == "comments" && id(2) != null && method == "PATCH" && only("body") ->
                made("review-comment-update") { remove("body"); put("comment_id", id(2)); put("comment", fields.optString("body")) }
            kind == "pulls" && path.size == 4 && path[1] == "comments" && path[3] == "reactions" && id(2) != null &&
                method == "POST" && only("content") && fields.optString("content").isNotEmpty() ->
                made("review-comment-reaction") { remove("content"); put("comment_id", id(2)); put("reaction", fields.optString("content")) }
            kind == "pulls" && path.size == 5 && path[1] == "comments" && path[3] == "reactions" && id(2) != null && id(4) != null &&
                method == "DELETE" && fields.length() == 0 ->
                made("review-comment-reaction-remove") { put("comment_id", id(2)); put("reaction_id", id(4)) }
            kind == "issues" && path.size == 4 && path[1] == "comments" && path[3] == "reactions" && id(2) != null &&
                method == "POST" && only("content") && fields.optString("content").isNotEmpty() ->
                made("issue-comment-reaction") { remove("content"); put("comment_id", id(2)); put("reaction", fields.optString("content")) }
            kind == "issues" && path.size == 5 && path[1] == "comments" && path[3] == "reactions" && id(2) != null && id(4) != null &&
                method == "DELETE" && fields.length() == 0 ->
                made("issue-comment-reaction-remove") { put("comment_id", id(2)); put("reaction_id", id(4)) }
            kind == "issues" && n != null && tail == "reactions" && method == "POST" && only("content") && fields.optString("content").isNotEmpty() ->
                made("pr-reaction") { remove("content"); put("pr_number", n); put("reaction", fields.optString("content")) }
            kind == "issues" && n != null && path.size == 4 && path[2] == "reactions" && id(3) != null &&
                method == "DELETE" && fields.length() == 0 ->
                made("pr-reaction-remove") { put("pr_number", n); put("reaction_id", id(3)) }
            kind == "issues" && n != null && tail == "assignees" && method in listOf("POST", "DELETE") && only("assignees") -> {
                val who = fields.optJSONArray("assignees")
                if (who != null && who.length() > 0) made(if (method == "POST") "issue-assignees" else "issue-assignees-remove") { put("issue_number", n) } else null
            }
            kind == "issues" && n != null && tail == "lock" && method == "PUT" && only("lock_reason") -> made("issue-lock") { put("issue_number", n) }
            kind == "issues" && n != null && tail == "lock" && method == "DELETE" && fields.length() == 0 -> made("issue-unlock") { put("issue_number", n) }
            kind == "pulls" && path.size == 1 && method == "POST" -> made("pr-create")
            kind == "pulls" && n != null && tail == "" && method == "PATCH" -> made("pr-update") {
                put("pr_number", n)
                if (has("base")) put("base_branch", remove("base"))
            }
            kind == "pulls" && n != null && tail == "merge" && method == "PUT" && only("sha", "merge_method", "commit_title", "commit_message") ->
                made("pr-merge") { put("pr_number", n); if (has("sha")) put("expected_head_sha", remove("sha")) }
            kind == "pulls" && n != null && tail == "requested_reviewers" && method in listOf("POST", "DELETE") ->
                made(if (method == "POST") "pr-request-reviewers" else "pr-remove-reviewers") { put("pr_number", n) }
            kind == "pulls" && n != null && tail == "reviews" && method == "POST" && only("event", "body", "commit_id") -> made("pr-review") {
                put("pr_number", n)
                put("action", remove("event") ?: "")
                if (has("body")) put("review", remove("body"))
            }
            kind == "actions" && path.size == 4 && path[1] == "runs" && path[3] == "rerun-failed-jobs" && method == "POST" &&
                fields.length() == 0 -> id(2)?.let { run -> made("rerun-failed") { put("run_id", run) } }
            kind == "actions" && path.size == 4 && path[1] == "jobs" && path[3] == "rerun" && method == "POST" &&
                fields.length() == 0 -> id(2)?.let { job -> made("rerun-job") { put("job_id", job) } }
            else -> null
        }
    }
}
