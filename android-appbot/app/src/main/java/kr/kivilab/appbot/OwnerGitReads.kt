package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only `git` verbs, answered without the write opt-in. The phone holds no readable work tree:
 * `status` reports what the app itself holds, the others read the enrolled repository on GitHub.
 * Anonymous first; the owner token is used only for a paired connection, as every other GitHub read does.
 */
internal object OwnerGitReads {
    const val USAGE = "usage: wkappbot git status | log [-n N] | branch | show SHA [--stat] | diff [--stat]"
    private const val NO_REPOSITORY = "Sign in first: run wkappbot_cli with args [\"git\",\"login\"] from the paired connection."
    private const val MAX_COMMITS = 30
    private const val MAX_FILES = 50
    private const val PATCH_BUDGET = 6000
    private val shaPattern = Regex("[0-9a-fA-F]{7,40}")
    private val secrets = listOf(
        Regex("gh[pousr]_[A-Za-z0-9]{16,}"), Regex("github_pat_[A-Za-z0-9_]{16,}"), Regex("sk-[A-Za-z0-9_-]{20,}"),
        Regex("AKIA[0-9A-Z]{16}"), Regex("xox[abprs]-[A-Za-z0-9-]{10,}"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)"),
        Regex("(?<=://)[^/\\s@]+@"),
    )

    /** What the app holds, without any credential. */
    data class Held(val login: JSONObject, val repository: String?, val branch: String?, val journal: JSONObject)

    fun redact(text: String): String = secrets.fold(text) { t, p -> p.replace(t, "[redacted]") }

    fun owns(argv: List<String>): Boolean = argv.firstOrNull() == "git" &&
        argv.getOrNull(1) in setOf("status", "log", "branch", "show", "diff")

    fun call(argv: List<String>, held: Held, release: Boolean, paired: Boolean, owner: GitHubReadRouter.Owner,
             fetch: (String, String?) -> Pair<Int, JSONObject?> = ::get): JSONObject {
        fun bad(error: String) = JSONObject().put("ok", false).put("error", error)
        val rest = argv.drop(2)
        val verb = argv.getOrNull(1)
        if (verb == "status") return if (rest.isEmpty()) status(held) else bad(USAGE)
        val count = when {
            verb != "log" || rest.isEmpty() -> 10
            rest.size == 2 && rest[0] == "-n" -> rest[1].toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_COMMITS)
            else -> null
        } ?: return bad(USAGE)
        val valid = when (verb) {
            "log" -> true
            "branch" -> rest.isEmpty()
            "show" -> rest.isNotEmpty() && shaPattern.matches(rest[0]) && (rest.size == 1 || rest.drop(1) == listOf("--stat"))
            "diff" -> rest.isEmpty() || rest == listOf("--stat")
            else -> false
        }
        if (!valid) return bad(USAGE)
        val repo = held.repository ?: return bad("github_no_matching_current_enrollment").put("remedy", NO_REPOSITORY)
        val branch = held.branch
        if (branch == null && verb != "branch" && verb != "show") return bad("no_selected_branch").put("remedy", NO_REPOSITORY)

        fun read(token: String?): JSONObject {
            fun ask(path: String): Pair<Int, JSONObject?> = fetch("/repos/$repo$path", token)
            fun failed(code: Int) = bad(if (code == 404) "github_not_found" else "github_read_failed").put("http_status", code)
            return try {
                when (verb) {
                    "log" -> ask("/commits?sha=${encode(branch!!)}&per_page=$count").let { (code, body) ->
                        if (body == null) failed(code).also {
                            if (code == 404) it.put("remedy", "The branch may not be pushed yet; see git status.")
                        } else JSONObject().put("ok", true).put("branch", branch)
                            .put("commits", items(body.getJSONArray("_items"), count, ::commit))
                    }
                    "branch" -> ask("/branches?per_page=50").let { (code, body) ->
                        if (body == null) failed(code) else JSONObject().put("ok", true)
                            .put("current", branch ?: JSONObject.NULL)
                            .put("remote", items(body.getJSONArray("_items"), 50) { it.getString("name") })
                            .put("truncated", body.optBoolean("_has_next"))
                    }
                    "show" -> ask("/commits/${rest[0]}").let { (code, body) ->
                        if (body == null) failed(code) else files(commit(body).put("ok", true),
                            body.optJSONArray("files"), patches = rest.size == 1)
                    }
                    else -> ask("").let { (code, info) ->
                        if (info == null) failed(code) else {
                            val base = info.getString("default_branch")
                            ask("/compare/${encode(base)}...${encode(branch!!)}").let { (compared, body) ->
                                if (body == null) failed(compared) else files(JSONObject().put("ok", true)
                                    .put("base", base).put("branch", branch)
                                    .put("ahead_by", body.optInt("ahead_by")).put("behind_by", body.optInt("behind_by")),
                                    body.optJSONArray("files"), patches = rest.isEmpty())
                            }
                        }
                    }
                }
            } catch (_: java.io.IOException) { bad("github_network_error")
            } catch (_: org.json.JSONException) { bad("github_invalid_response") }
        }
        return GitHubAccess.resolve(read(null), release, paired, { owner.read(repo) { read(it) } })
    }

    private fun status(held: Held): JSONObject {
        val out = JSONObject(held.login.toString())
        if (!out.has("ok")) out.put("ok", true)
        out.put("repository", held.repository ?: JSONObject.NULL).put("branch", held.branch ?: JSONObject.NULL)
        OwnerGitJournal.describe(held.journal, out)
        return out
    }

    private fun get(path: String, token: String?): Pair<Int, JSONObject?> =
        PublicSdkActions.getJson(path, 4 * 1024 * 1024, allowArray = true, token = token, deadlineMs = 8000)

    private fun encode(ref: String) = java.net.URLEncoder.encode(ref, "UTF-8").replace("+", "%20")

    private fun <T : Any> items(array: JSONArray, limit: Int, map: (JSONObject) -> T) =
        JSONArray((0 until minOf(array.length(), limit)).map { map(array.getJSONObject(it)) })

    /** Author name only: no e-mail address, no URL. */
    private fun commit(row: JSONObject): JSONObject {
        val inner = row.optJSONObject("commit")
        val author = inner?.optJSONObject("author")
        return JSONObject().put("sha", row.optString("sha"))
            .put("author", redact(author?.optString("name").orEmpty()))
            .put("date", author?.optString("date").orEmpty())
            .put("message", redact(inner?.optString("message").orEmpty().take(600)))
    }

    private fun files(out: JSONObject, files: JSONArray?, patches: Boolean): JSONObject {
        var budget = PATCH_BUDGET
        var cut = (files?.length() ?: 0) > MAX_FILES
        val rows = items(files ?: JSONArray(), MAX_FILES) { file ->
            val row = JSONObject().put("file", file.optString("filename")).put("status", file.optString("status"))
                .put("additions", file.optInt("additions")).put("deletions", file.optInt("deletions"))
            if (patches) {
                val patch = redact(file.optString("patch"))
                if (patch.length > budget) cut = true
                if (budget > 0 && patch.isNotEmpty()) row.put("patch", patch.take(budget))
                budget = (budget - patch.length).coerceAtLeast(0)
            }
            row
        }
        return out.put("files", rows).put("truncated", cut)
    }
}
