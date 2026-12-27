package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OwnerGitReadsTest {
    private val fake = "ghp_" + "x".repeat(36)
    private val calls = mutableListOf<Pair<String, String?>>()
    private var ownerAsked = 0
    private val owner = object : GitHubReadRouter.Owner {
        override fun read(repo: String, run: (String) -> JSONObject) = run("owner-token").also { ownerAsked++ }
        override fun issue(query: GitHubIssueDetails.Query) = JSONObject()
        override fun enrolledRepository(): String? = "o/r"
    }
    private val held = OwnerGitReads.Held(JSONObject().put("ok", true).put("state", "enrolled"), "o/r", "work",
        JSONObject())

    private fun commit(sha: String) = JSONObject().put("sha", sha).put("commit", JSONObject()
        .put("message", "fix $fake https://user:pw@example.com/x").put("author",
            JSONObject().put("name", "A").put("email", "a@example.com").put("date", "2026-01-01T00:00:00Z")))
    private val files = JSONArray().put(JSONObject().put("filename", "a.txt").put("status", "modified")
        .put("additions", 2).put("deletions", 1).put("patch", "+token $fake"))

    private fun remote(path: String, token: String?): Pair<Int, JSONObject?> {
        calls += path to token
        return 200 to when {
            path.startsWith("/repos/o/r/commits?") -> JSONObject().put("_items", JSONArray().put(commit("a1b2c3d")))
            path.startsWith("/repos/o/r/branches") -> JSONObject().put("_items", JSONArray().put(JSONObject().put("name", "main")))
            path.startsWith("/repos/o/r/commits/") -> commit("a1b2c3d").put("files", files)
            path.startsWith("/repos/o/r/compare/") -> JSONObject().put("ahead_by", 1).put("behind_by", 0).put("files", files)
            else -> JSONObject().put("default_branch", "main")
        }
    }

    private fun run(vararg a: String, state: OwnerGitReads.Held = held, paired: Boolean = false,
                    fetch: (String, String?) -> Pair<Int, JSONObject?> = ::remote) =
        OwnerGitReads.call(listOf("git", *a), state, true, paired, owner, fetch)

    @Test fun everyReadVerbAnswersUnpairedWithoutTheOwnerToken() {
        for (verb in listOf(arrayOf("status"), arrayOf("log", "-n", "3"), arrayOf("branch"),
            arrayOf("show", "a1b2c3d", "--stat"), arrayOf("diff"), arrayOf("diff", "--stat"))) {
            val reply = run(*verb)
            assertTrue("${verb.toList()} $reply", reply.getBoolean("ok"))
            assertFalse(reply.toString(), reply.toString().contains(fake))
            assertFalse(reply.toString().contains("user:pw"))
            assertFalse(reply.toString().contains("a@example.com"))
        }
        assertTrue(calls.all { it.second == null })
        assertEquals(0, ownerAsked)
        assertTrue(calls.any { it.first == "/repos/o/r/commits?sha=work&per_page=3" })
        assertTrue(calls.any { it.first == "/repos/o/r/compare/main...work" })
    }

    @Test fun statCarriesNoPatchAndPlainDiffIsRedacted() {
        assertFalse(run("diff", "--stat").getJSONArray("files").getJSONObject(0).has("patch"))
        assertEquals("+token [redacted]", run("diff").getJSONArray("files").getJSONObject(0).getString("patch"))
    }

    @Test fun privateRepositoryNeedsThePairedConnection() {
        val private: (String, String?) -> Pair<Int, JSONObject?> =
            { path, token -> if (token == null) 404 to null else remote(path, token) }
        assertEquals(GitHubAccess.NOT_PAIRED, run("log", fetch = private).getString("owner_error"))
        assertEquals(0, ownerAsked)
        assertTrue(run("log", paired = true, fetch = private).getBoolean("ok"))
    }

    @Test fun badArgumentsNeverReachTheNetwork() {
        for (verb in listOf(arrayOf("status", "x"), arrayOf("log", "-n", "0"), arrayOf("log", "--all"),
            arrayOf("branch", "-D", "main"), arrayOf("show", "../x"), arrayOf("diff", "main")))
            assertEquals(OwnerGitReads.USAGE, run(*verb).getString("error"))
        assertTrue(calls.isEmpty())
    }

    @Test fun withoutEnrollmentTheRefusalNamesTheRemedyAndStatusStillAnswers() {
        val none = OwnerGitReads.Held(JSONObject().put("ok", true).put("state", "not_enrolled"), null, null, JSONObject())
        assertTrue(run("status", state = none).getBoolean("ok"))
        assertTrue(run("log", state = none).getString("remedy").contains("git"))
        assertTrue(calls.isEmpty())
    }

    @Test fun journalTracksUncommittedUnpushedAndTheLastPush() {
        var j = OwnerGitJournal.record(JSONObject(), "file-write", "a.txt", null, true, null, "work", 1)
        fun status() = JSONObject().also { OwnerGitJournal.describe(j, it) }
        assertEquals("[\"a.txt\"]", status().getJSONArray("uncommitted_files").toString())
        j = OwnerGitJournal.record(j, "commit", "a.txt", "a1b2c3d", true, null, "work", 2)
        assertEquals("[]", status().getJSONArray("uncommitted_files").toString())
        assertEquals("[\"a1b2c3d\"]", status().getJSONArray("unpushed_commits").toString())
        j = OwnerGitJournal.record(j, "push", null, null, false, "Remote rejected $fake", "work", 3)
        assertEquals("[\"a1b2c3d\"]", status().getJSONArray("unpushed_commits").toString())
        assertFalse(status().getJSONObject("last_push").getString("error").contains(fake))
        j = OwnerGitJournal.record(j, "push", null, null, true, null, "work", 4)
        assertEquals("[]", status().getJSONArray("unpushed_commits").toString())
    }
}
