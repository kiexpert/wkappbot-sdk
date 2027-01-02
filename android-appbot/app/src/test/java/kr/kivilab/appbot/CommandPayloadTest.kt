package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The harness reads a typed argv as a shell line: text payloads (a file's content, a gh --body) were read as shell
 * syntax and more than ten `{a, b}` groups in them were refused with "a brace expansion too large to read"
 * (2027-01-02, phone 7.14.1004.2303). CommandPayload masks only those payload positions for the gate.
 */
class CommandPayloadTest {
    private val braces = (1..12).joinToString(" ") { "{a$it, b$it}" }

    @Test fun gitFilePayloadsAreMaskedAndEverythingElseIsKept() {
        val write = listOf("git", "file-write", "docs/notes.md", "text $braces")
        val maskedWrite = CommandPayload.mask(write)
        assertEquals(listOf("git", "file-write", "docs/notes.md", CommandPayload.marker(write[3])), maskedWrite)
        assertEquals(write, listOf("git", "file-write", "docs/notes.md", "text $braces")) // the caller's list is not changed

        val edit = listOf("git", "file-edit", "a.kt", "old $braces", "new $braces")
        assertEquals(listOf("git", "file-edit", "a.kt", CommandPayload.marker(edit[3]), CommandPayload.marker(edit[4])),
            CommandPayload.mask(edit))

        val commit = listOf("git", "commit", "a.kt", "feat: {a, b} {c, d} {e, f} {g, h} {i, j} {k, l} and more")
        assertEquals(listOf("git", "commit", "a.kt", CommandPayload.marker(commit[3])), CommandPayload.mask(commit))

        // Other git verbs, other tools and a shell command are not data payloads of a typed verb: left as they are.
        for (argv in listOf(listOf("git", "push", "fix/x"), listOf("git", "status"), listOf("git", "branch-create", "fix/x"),
            listOf("git", "use", "kiexpert/wkappbot-sdk"), listOf("git", "file-write", "only-path"),
            listOf("exec", "python3", "-c", "print({'a': 1, 'b': 2})"), listOf("exec", "bash", "-c", "echo {a,b} {c,d}"))) {
            assertEquals(argv.toString(), argv, CommandPayload.mask(argv))
        }
    }

    @Test fun ghTextFlagsAreMaskedButApiFieldsAreJudged() {
        val body = "see $braces"
        val pr = listOf("exec", "gh", "pr", "create", "-R", "o/r", "--title", "t {a,b}", "--body", body, "--base", "main")
        assertEquals(listOf("exec", "gh", "pr", "create", "-R", "o/r", "--title", CommandPayload.marker("t {a,b}"),
            "--body", CommandPayload.marker(body), "--base", "main"), CommandPayload.mask(pr))

        assertEquals(listOf("issue", "comment", "7", "--body=" + CommandPayload.marker("long $braces")),
            CommandPayload.maskGhArgs(listOf("issue", "comment", "7", "--body=long $braces")))
        assertEquals(listOf("pr", "comment", "7", "-b", CommandPayload.marker(body)),
            CommandPayload.maskGhArgs(listOf("pr", "comment", "7", "-b", body)))
        assertEquals(listOf("pr", "create", "--title", CommandPayload.marker("t"), "--body", CommandPayload.marker(body)),
            CommandPayload.maskGhArgs(listOf("pr", "create", "--title", "t", "--body", body)))
        assertEquals(listOf("release", "create", "v1", "-n", CommandPayload.marker("notes $braces")),
            CommandPayload.maskGhArgs(listOf("release", "create", "v1", "-n", "notes $braces")))

        // Attached short values (-bTEXT / -b=TEXT), and nothing after -- is read as a flag.
        assertEquals(listOf("pr", "create", "-b" + CommandPayload.marker("Body"), "-t" + CommandPayload.marker("Title")),
            CommandPayload.maskGhArgs(listOf("pr", "create", "-bBody", "-tTitle")))
        assertEquals(listOf("pr", "comment", "7", "-b" + CommandPayload.marker("Body")),
            CommandPayload.maskGhArgs(listOf("pr", "comment", "7", "-b=Body")))
        assertEquals(listOf("pr", "comment", "7", "--", "--body", body),
            CommandPayload.maskGhArgs(listOf("pr", "comment", "7", "--", "--body", body)))

        // gh api fields are what the risk floor reads: a GraphQL query and force=true are never masked.
        val gql = listOf("api", "graphql", "-f", "query=mutation{deleteRef(input:{}){id}}")
        assertEquals(gql, CommandPayload.maskGhArgs(gql))
        val force = listOf("api", "-X", "PATCH", "repos/o/r/git/refs/heads/x", "-F", "force=true")
        assertEquals(force, CommandPayload.maskGhArgs(force))
        // A gh api field whose key is payload text is data too: the key stays, the value is masked.
        assertEquals(listOf("api", "-X", "POST", "repos/o/r/issues/7/comments", "-f", "body=" + CommandPayload.marker(body)),
            CommandPayload.maskGhArgs(listOf("api", "-X", "POST", "repos/o/r/issues/7/comments", "-f", "body=$body")))
        assertEquals(listOf("api", "-X", "POST", "repos/o/r/issues", "-F", "title=" + CommandPayload.marker("t"), "-f", "labels[]=bug"),
            CommandPayload.maskGhArgs(listOf("api", "-X", "POST", "repos/o/r/issues", "-F", "title=t", "-f", "labels[]=bug")))
        assertEquals(listOf("api", "--field=comment=" + CommandPayload.marker(body)),
            CommandPayload.maskGhArgs(listOf("api", "--field=comment=$body")))
        // A flag of another command with the same letter is not a text flag here.
        assertEquals(listOf("api", "-t", "{{.name}}"), CommandPayload.maskGhArgs(listOf("api", "-t", "{{.name}}")))
        assertEquals(listOf("pr", "list", "-R", "o/r", "--json", "number,title"), CommandPayload.maskGhArgs(listOf("pr", "list", "-R", "o/r", "--json", "number,title")))
    }

    @Test fun writeBodyTextFieldsAreMaskedAndAddressesAreKept() {
        val body = JSONObject().put("body", "long $braces").put("labels", JSONArray(listOf("bug", "help wanted")))
            .put("sha", "abc").put("force", true)
        val masked = CommandPayload.maskWriteBody(body)
        assertEquals(CommandPayload.marker("long $braces"), masked.getString("body"))
        assertEquals("bug", masked.getJSONArray("labels").getString(0))
        assertEquals("abc", masked.getString("sha"))
        assertTrue(masked.getBoolean("force"))
        assertEquals("long $braces", body.getString("body")) // the real body is untouched
        val review = JSONObject().put("body", "looks right").put("comments",
            JSONArray(listOf(JSONObject().put("body", "x $braces").put("path", "a.kt").put("line", 12))))
        val maskedReview = CommandPayload.maskWriteBody(review)
        assertEquals(CommandPayload.marker("looks right"), maskedReview.getString("body"))
        val comment = maskedReview.getJSONArray("comments").getJSONObject(0)
        assertEquals(CommandPayload.marker("x $braces"), comment.getString("body"))
        assertEquals("a.kt", comment.getString("path")); assertEquals(12, comment.getInt("line"))
        val merge = JSONObject().put("sha", "abc").put("commit_title", "t $braces").put("commit_message", "m $braces")
        assertEquals(CommandPayload.marker("t $braces"), CommandPayload.maskWriteBody(merge).getString("commit_title"))
        assertEquals(CommandPayload.marker("m $braces"), CommandPayload.maskWriteBody(merge).getString("commit_message"))
    }

    @Test fun markersArePlainAsciiWithTheUtf8Size() {
        assertEquals("appbot-text-6", CommandPayload.marker("한글"))
        val marker = CommandPayload.marker("x".repeat(1500))
        assertTrue(marker, marker.all { it.isLetterOrDigit() || it == '-' })
        assertEquals("appbot-text-1500", marker)
    }

    @Test fun theJudgedLinesGoThroughCommandPayload() {
        val server = File("src/main/java/kr/kivilab/appbot/McpServer.kt").readText()
        assertTrue(server.contains("CoreCommandGate.cliLine(CommandPayload.mask(judged)"))
        assertTrue(server.contains("GhShape.line(it.method, it.route, CommandPayload.maskWriteBody(it.body))"))
        assertFalse(server.contains("CoreCommandGate.cliLine(judged, "))
        val tool = File("src/main/java/kr/kivilab/appbot/ExecTool.kt").readText()
        assertTrue(tool.contains("CommandPayload.maskBundled(b.name, b.args)"))
    }
}
