package kr.kivilab.appbot

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One gh-shaped road for every GitHub write. No network: nothing here sends a request. */
class GhRoadTest {
    private val repo = "octo/demo"
    private val sha = "a".repeat(40)

    private val writes: List<Pair<String, JSONObject>> = listOf(
        "comment" to json("pr_number" to 7, "comment" to "it's done [skill: on-load]"),
        "issue-create" to json("title" to "a title", "body" to "b", "labels" to JSONArray(listOf("bug"))),
        "pr-create" to json("title" to "t", "head" to "x", "base" to "main", "draft" to true),
        "pr-merge" to json("pr_number" to 7, "expected_head_sha" to sha, "merge_method" to "squash"),
        "pr-update" to json("pr_number" to 7, "state" to "closed", "base_branch" to "dev"),
        "issue-update" to json("issue_number" to 7, "title" to "n", "assignees" to JSONArray(listOf("a", "b"))),
        "pr-label" to json("pr_number" to 7, "label" to "ready"),
        "issue-labels" to json("issue_number" to 7, "labels" to JSONArray(listOf("bug", "help wanted"))),
        "issue-label-remove" to json("issue_number" to 7, "label" to "c++ help/wanted"),
        "comment-update" to json("comment_id" to 9, "comment" to "fixed [skill: on-load]"),
        "review-reply" to json("pr_number" to 7, "comment_id" to 5, "comment" to "done [skill: on-load]"),
        "pr-review" to json("pr_number" to 7, "action" to "COMMENT", "review" to "looks right [skill: on-load]"),
        "pr-request-reviewers" to json("pr_number" to 7, "reviewers" to JSONArray(listOf("a"))),
        "pr-remove-reviewers" to json("pr_number" to 7, "reviewers" to JSONArray(listOf("a"))),
        "rerun-failed" to json("run_id" to 9),
        "rerun-job" to json("job_id" to 9),
        "review-comment-update" to json("comment_id" to 5, "comment" to "fixed [skill: on-load]"),
        "issue-assignees" to json("issue_number" to 7, "assignees" to JSONArray(listOf("alice", "bob"))),
        "issue-assignees-remove" to json("issue_number" to 7, "assignees" to JSONArray(listOf("alice"))),
        "issue-lock" to json("issue_number" to 7, "lock_reason" to "resolved"),
        "issue-unlock" to json("issue_number" to 7),
        "issue-comment-reaction" to json("comment_id" to 9, "reaction" to "heart"),
        "pr-reaction" to json("pr_number" to 7, "reaction" to "+1"),
        "review-comment-reaction" to json("comment_id" to 5, "reaction" to "rocket"),
        "issue-comment-reaction-remove" to json("comment_id" to 9, "reaction_id" to 123),
        "pr-reaction-remove" to json("pr_number" to 7, "reaction_id" to 123),
        "review-comment-reaction-remove" to json("comment_id" to 5, "reaction_id" to 123),
    )

    private fun json(vararg pairs: Pair<String, Any>) = JSONObject().also { o -> pairs.forEach { o.put(it.first, it.second) } }
    private fun argv(verb: String, body: JSONObject) = listOf("git", "github", verb, repo, body.toString())

    private fun sorted(o: JSONObject) = o.keys().asSequence().sorted().map { "$it=${o.get(it)}" }.toList().toString()

    /** The words a shell would make of a line this app writes (single quotes only). */
    private fun words(line: String): List<String> {
        val out = mutableListOf<String>()
        val word = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quoted -> if (c == '\'') quoted = false else word.append(c)
                c == '\'' -> quoted = true
                c == '\\' -> { i++; word.append(line[i]) }
                c == ' ' -> { out.add(word.toString()); word.clear() }
                else -> word.append(c)
            }
            i++
        }
        out.add(word.toString())
        return out
    }

    @Test fun everyWriteReadsBackFromItsGhLineAsTheSameOperation() {
        for ((verb, body) in writes) {
            val op = checkNotNull(GitHubWriteTools.parse(argv(verb, body))) { verb }
            val line = GhShape.line(op.method, op.route, op.body)
            assertTrue(line, line.startsWith("gh api -X ${op.method} repos/$repo/"))
            val back = checkNotNull(GitHubWriteTools.parse(checkNotNull(GhShape.typed(words(line))) { line })) { line }
            assertEquals(line, listOf(op.verb, op.method, op.route), listOf(back.verb, back.method, back.route))
            assertEquals(line, sorted(op.body), sorted(back.body))
        }
    }

    @Test fun readyAndDraftHaveAGhForm() {
        assertEquals(listOf("git", "pr", "ready", repo, "7"), GhShape.typed(listOf("gh", "pr", "ready", "7", "-R", repo)))
        assertEquals(listOf("git", "pr", "draft", repo, "7"), GhShape.typed(listOf("gh", "pr", "ready", "7", "--undo", "-R", repo)))
        assertTrue(GhShape.lifecycle("ready", repo, 7).startsWith("gh api graphql -f query="))
    }

    @Test fun anUnknownRouteOrFlagIsNotAvailable() {
        for (line in listOf("gh repo delete octo/demo", "gh api -X DELETE repos/octo/demo",
            "gh api -X DELETE repos/octo/demo/git/refs/heads/x", "gh api -X PATCH repos/octo/demo/git/refs/heads/x -F force=true",
            "gh api -H a:b repos/octo/demo/issues/1/comments -f body=x", "gh api repos/octo/demo/issues/1/comments -F body=@f",
            "gh api --hostname x repos/octo/demo/issues -f title=t", "gh api repos/octo/demo/issues/1/comments", "gh auth token")) {
            assertNull(line, GhShape.typed(line.split(' ')))
        }
    }

    private fun gateWith(vararg read: String) = McpActionGate().also { gate ->
        gate.check("s", "wkappbot_cli", json("args" to JSONArray(listOf("skill", "search", "one", "two", "three"))))
        gate.check("s", "a11y_click", JSONObject()) // the one-time briefing
        read.forEach { gate.recordRead("s", it, null, null) }
    }

    private fun refused(gate: McpActionGate, tool: String, args: JSONObject): String? =
        (gate.check("s", tool, args) as? McpActionGate.Decision.Refuse)?.takeIf { it.lock == "comment-skill" }?.text

    private fun comment(text: String) = listOf(
        "github_add_comment_to_issue" to json("repo_full_name" to repo, "pr_number" to 7, "comment" to text),
        "github_update_issue_comment" to json("repo_full_name" to repo, "comment_id" to 9, "comment" to text),
        "github_update_review_comment" to json("repo_full_name" to repo, "comment_id" to 5, "comment" to text),
        "github_reply_to_review_comment" to json("repo_full_name" to repo, "pr_number" to 7, "comment_id" to 5, "comment" to text),
        "github_add_review_to_pr" to json("repo_full_name" to repo, "pr_number" to 7, "action" to "APPROVE", "review" to text),
        "wkappbot_cli" to json("args" to JSONArray(argv("comment", json("pr_number" to 7, "comment" to text)))),
        "wkappbot_cli" to json("args" to JSONArray(argv("comment-update", json("comment_id" to 9, "comment" to text)))),
        "wkappbot_cli" to json("args" to JSONArray(argv("review-reply", json("pr_number" to 7, "comment_id" to 5, "comment" to text)))),
        "wkappbot_cli" to json("args" to JSONArray(argv("review-comment-update", json("comment_id" to 5, "comment" to text)))),
        "wkappbot_cli" to json("args" to JSONArray(listOf("gh", "api", "repos/$repo/issues/7/comments", "-f", "body=$text"))),
        "wkappbot_cli" to json("args" to JSONArray(listOf("gh", "api", "repos/$repo/pulls/7/reviews", "-f", "event=COMMENT", "-f", "body=$text"))),
        "wkappbot_cli" to json("args" to JSONArray(listOf("gh", "api", "-X", "PATCH", "repos/$repo/issues/comments/9", "-f", "body=$text"))),
        "wkappbot_cli" to json("args" to JSONArray(listOf("gh", "api", "-X", "POST", "repos/$repo/pulls/7/comments/5/replies", "-f", "body=$text"))),
        "wkappbot_cli" to json("args" to JSONArray(listOf("gh", "api", "-X", "PATCH", "repos/$repo/pulls/comments/5", "-f", "body=$text"))),
    )

    @Test fun aCommentWithoutAReadSkillTagIsRefusedOnEveryRoad() {
        val gate = gateWith("on-load")
        for ((tool, args) in comment("fixed")) assertNotNull("$tool $args", refused(gate, tool, args))
        for ((tool, args) in comment("fixed [skill: never-read]")) assertNotNull("$tool $args", refused(gate, tool, args))
        for ((tool, args) in comment("fixed\n[skill: on-load]")) assertNull("$tool $args", refused(gate, tool, args))
        for ((tool, args) in comment("@dependabot rebase")) assertNull("$tool $args", refused(gate, tool, args))
    }

    @Test fun aBareApprovalAndOtherWritesNeedNoTag() {
        val gate = gateWith()
        assertNull(refused(gate, "github_add_review_to_pr", json("repo_full_name" to repo, "pr_number" to 7, "action" to "APPROVE")))
        for ((verb, body) in writes.filter { it.first !in setOf("comment", "pr-review", "comment-update", "review-comment-update", "review-reply") }) {
            assertNull(verb, refused(gate, "wkappbot_cli", json("args" to JSONArray(argv(verb, body)))))
        }
    }

    /** The write itself is reachable only past the gate: one caller each, and both are in McpServer's judged branch. */
    @Test fun eachSenderHasOneCaller() {
        val main = File("src/main/java/kr/kivilab/appbot").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(main.size > 50)
        fun callers(call: String) = main.flatMap { f -> f.readLines().filter { call in it && "fun " !in it }.map { f.name } }
        assertEquals(listOf("OwnerGitWorkspace.kt"), callers("GitHubWriteTools.send("))
        assertEquals(listOf("OwnerGitWorkspace.kt"), callers("GitHubReviewLifecycle.call("))
        assertEquals(listOf("McpServer.kt"), callers("OwnerGitWorkspace.githubWrite("))
        assertEquals(listOf("McpServer.kt"), callers("OwnerGitWorkspace.githubReviewLifecycle("))
        val server = main.first { it.name == "McpServer.kt" }.readText()
        val judged = server.indexOf("CoreCommandGate.ghRefusal(applicationContext, line)")
        assertTrue(judged > 0 && judged < server.indexOf("OwnerGitWorkspace.githubWrite(") &&
            judged < server.indexOf("OwnerGitWorkspace.githubReviewLifecycle("))
    }
}
