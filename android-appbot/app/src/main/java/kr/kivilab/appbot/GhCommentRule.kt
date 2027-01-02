package kr.kivilab.appbot

import org.json.JSONObject

/**
 * A comment, review or reply on a pull request or issue names a skill this session has read, as `[skill: ID]`.
 * The same rule as the harness's pr-comment-skill check; on the phone the read set is the device lock's own.
 * Only the ID is asked for: a comment on a public repository carries no text of a skill.
 */
internal object GhCommentRule {
    private val TAG = Regex("\\[skill:\\s*([A-Za-z0-9_.-]+)\\s*]")
    private val BOT = Regex("@(?:dependabot|renovate|[\\w.-]+\\[bot])\\s+[a-z][a-z-]*(?:\\s+[\\w./-]+)?", RegexOption.IGNORE_CASE)

    /** The text this call would post as a comment or review, or null when it posts none. */
    fun body(tool: String, args: JSONObject, argv: List<String>): String? {
        fun text(o: JSONObject, comment: String?, review: String?): String? {
            val parts = mutableListOf<String>()
            comment?.let { o.opt(it) as? String }?.let(parts::add)
            review?.let { o.opt(it) as? String }?.let(parts::add)
            o.optJSONArray("file_comments")?.let { rows ->
                for (i in 0 until rows.length()) (rows.optJSONObject(i)?.opt("body") as? String)?.let(parts::add)
            }
            return parts.filter { it.isNotBlank() }.joinToString("\n").ifEmpty { null }
        }
        if (tool == "github_add_comment_to_issue") return text(args, "comment", null)
        if (tool == "github_update_issue_comment" || tool == "github_reply_to_review_comment" ||
            tool == "github_update_review_comment") return text(args, "comment", null)
        if (tool == "github_add_review_to_pr") return text(args, null, "review")
        if (tool != "wkappbot_cli") return null
        val own = if (argv.firstOrNull() == "gh") GhShape.typed(argv) ?: return null else argv
        if (own.size != 5 || own.take(2) != listOf("git", "github")) return null
        val json = runCatching { JSONObject(own[4]) }.getOrNull() ?: return null
        return when (own[2]) {
            "comment", "comment-update", "review-reply", "review-comment-update" -> text(json, "comment", null)
            "pr-review" -> text(json, null, "review")
            else -> null
        }
    }

    /** null when the text may be posted, else why not. [read] holds the session's read skill ids in lower case. */
    fun refusal(body: String, read: Set<String>): String? {
        val ids = TAG.findAll(body).map { it.groupValues[1] }.toList()
        if (ids.isEmpty()) {
            val t = body.trim()
            if (t.length <= 60 && '\n' !in t && '\r' !in t && BOT.matches(t)) return null
            return "This comment names no AppBot skill, so it was NOT posted. Run wkappbot_cli \"skill search <three or more words>\", " +
                "read the skill that fits, add the line [skill: ID] and send again. Only the ID goes in the comment."
        }
        if (ids.any { it.lowercase() in read }) return null
        return "[skill: ${ids.first()}] was not read in this session, so nothing was posted. " +
            "Read it with wkappbot_cli \"skill read ${ids.first()}\", then send again. Only the ID goes in the comment."
    }
}
