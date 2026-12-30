package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two `exec gh` bypasses an r1874/r1902 device run reproduced, judged the way the app judges them:
 *
 * 1. `exec bash -c "gh repo delete ..."` — a shell wrapper hid the gh command from the gh risk floor, which only
 *    judged the bundled/typed `gh ...` line. [GhCommandGuard.ghCommands] now finds every gh command in the shell text
 *    and [CoreCommandGate.shellGhRefusal] hands each to the same floor.
 * 2. `exec gh auth token` (and `gh auth status --show-token`) — a credential dump no rule named.
 *
 * No Android, no network: only the static guard and the lines it is wired into are read here.
 */
class ExecGhBypassGuardTest {
    private fun refused(args: List<String>) = GhCommandGuard.staticRefusal(args)

    private fun allowed(args: List<String>) = assertNull(args.toString(), refused(args))

    private fun blocked(args: List<String>) = assertNotNull(args.toString(), refused(args))

    private fun found(text: String) = GhCommandGuard.ghCommands(text)

    private fun deleteCmd(repo: String = "octo/demo") = listOf("repo", "delete", repo)

    // ---- the risk floor keeps its four classes (blocked before this change on the gh roads) ----

    @Test fun aRepositoryOrRefDeletionStaysBlocked() {
        for (args in listOf(
            listOf("repo", "delete", "kiexpert/fake-should-block", "--yes"),
            listOf("api", "-X", "DELETE", "repos/kiexpert/fake"),
            listOf("api", "--method", "DELETE", "repos/octo/demo/git/refs/heads/x"),
            listOf("api", "-XDELETE", "repos/octo/demo/branches/main"),
            listOf("api", "--method=DELETE", "repos/octo/demo"),
            listOf("api", "-X", "PATCH", "repos/octo/demo/git/refs/heads/x", "-F", "force=true"),
        )) blocked(args)
    }

    // ---- bypass 1: a shell wrapper no longer hides the gh command ----

    @Test fun aGhCommandInsideAShellWrapperIsFound() {
        assertEquals(listOf(deleteCmd("kiexpert/fake-should-block") + "--yes"),
            found("bash -c \"gh repo delete kiexpert/fake-should-block --yes\""))
        assertEquals(listOf(listOf("api", "-X", "DELETE", "repos/kiexpert/fake")), found("sh -c 'gh api -X DELETE repos/kiexpert/fake'"))
        assertEquals(listOf(listOf("auth", "token")), found("bash -lc \"gh auth token\""))
        assertEquals(listOf(listOf("auth", "token")), found("/bin/sh -c \"gh auth token\""))
        assertEquals(listOf(listOf("auth", "status", "--show-token")), found("zsh -xc \"gh auth status --show-token\""))
        // arguments before the command text, and a compound option
        assertEquals(listOf(deleteCmd()), found("bash -e -c \"gh repo delete octo/demo\""))
        assertEquals(listOf(deleteCmd()), found("bash --noprofile --norc -c 'gh repo delete octo/demo'"))
    }

    @Test fun theWaysToNameTheProgramInsideTheWrapperAreAllRead() {
        for (text in listOf(
            "gh repo delete octo/demo",
            "/usr/bin/gh repo delete octo/demo",
            "/data/user/0/kr.kivilab.appbot/files/runtimes/bin/gh repo delete octo/demo",
            "command gh repo delete octo/demo",
            "exec gh repo delete octo/demo",
            "env gh repo delete octo/demo",
            "env GH_TOKEN=exported gh repo delete octo/demo",
            "sudo -u shell gh repo delete octo/demo",
            "nohup gh repo delete octo/demo",
            "timeout 5 gh repo delete octo/demo",
            "xargs -n1 gh repo delete octo/demo",
            "eval 'gh repo delete octo/demo'",
            "sh -c 'sh -c \"gh repo delete octo/demo\"'",
        )) assertEquals(text, listOf(deleteCmd()), found(text))
    }

    @Test fun chainingAndSubstitutionInsideTheShellTextAreFollowed() {
        for (text in listOf(
            "true && gh repo delete octo/demo",
            "true; gh repo delete octo/demo",
            "true || gh repo delete octo/demo",
            "echo x | gh repo delete octo/demo",
            "echo x & gh repo delete octo/demo",
            "echo x\ntrue\ngh repo delete octo/demo",
            "(gh repo delete octo/demo)",
            "echo $(gh repo delete octo/demo)",
            "echo `gh repo delete octo/demo`",
            "bash -c 'echo $(gh repo delete octo/demo)'",
        )) assertTrue(text, found(text).contains(deleteCmd()))
    }

    @Test fun aQuotedWordIsNotACommandButARealOneAfterItStillIs() {
        // `echo "gh repo delete x"` is an announcement: the quoted text is one argument of echo
        assertTrue(found("echo \"gh repo delete octo/demo\"").isEmpty())
        assertTrue(found("echo 'gh auth token'").isEmpty())
        assertTrue(found("git commit -m \"guard gh auth token\"").isEmpty())
        assertTrue(found("printf '%s\\n' \"gh repo delete octo/demo\"").isEmpty())
        // ... yet a real command on the same line is still read
        assertTrue(found("echo \"gh auth token\"; gh auth token").contains(listOf("auth", "token")))
        // and a quoted command the shell will actually run is a command
        assertEquals(listOf(listOf("auth", "token")), found("bash -c 'gh auth token'"))
        assertEquals(listOf(listOf("auth", "token")), found("sh -c \"echo start; gh auth token\""))
        // a redirection target is a file name, not a command
        assertTrue(found("gh pr list > /dev/null").contains(listOf("pr", "list")))
    }

    @Test fun aShellRefusalIsTheOneTheTypedGhLineGets() {
        for (text in listOf(
            "bash -c \"gh repo delete kiexpert/fake-should-block --yes\"",
            "sh -c \"gh api -X DELETE repos/kiexpert/fake\"",
            "bash -lc \"gh auth token\"",
            "sh -c \"gh auth status --show-token\"",
            "/bin/sh -c \"gh api --method DELETE repos/octo/demo/git/refs/heads/x\"",
            "bash -c \"echo start; sudo /usr/bin/gh repo delete octo/demo\"",
        )) {
            val why = GhCommandGuard.shellRefusal(text)
            assertNotNull(text, why)
            assertTrue(why, why!!.startsWith("WKAppBot harness refused the command: "))
        }
    }

    // ---- bypass 2: a credential dump ----

    @Test fun aTokenDumpIsRefusedOnEveryForm() {
        for (args in listOf(
            listOf("auth", "token"),
            listOf("auth", "token", "-h", "github.com"),
            listOf("auth", "-h", "github.com", "token"),
            listOf("--hostname", "github.com", "auth", "token"),
            listOf("auth", "status", "--show-token"),
            listOf("auth", "status", "-t"),
            listOf("auth", "git-credential", "get"),
        )) blocked(args)
        assertTrue(GhCommandGuard.staticRefusal(listOf("auth", "token"))!!.contains("credential"))
    }

    // ---- the ordinary gh work the app does must keep running ----

    @Test fun theOrdinaryGhWorkIsKept() {
        for (args in listOf(
            listOf("auth", "status"),
            listOf("auth", "status", "--hostname", "github.com"),
            listOf("auth", "login"),
            listOf("auth", "logout"),
            listOf("auth", "setup-git"),
            listOf("--version"),
            listOf("--help"),
            listOf("pr", "list", "--repo", "octo/demo"),
            listOf("pr", "diff", "7", "--repo", "octo/demo"),
            listOf("issue", "list"),
            listOf("repo", "view", "octo/demo"),
            listOf("api", "repos/octo/demo"),
            listOf("api", "repos/octo/demo/issues", "-f", "title=t"),
            listOf("api", "-X", "POST", "repos/octo/demo/issues/7/comments", "-f", "body=x"),
            listOf("api", "-X", "DELETE", "repos/octo/demo/issues/7/labels/bug"),
            listOf("api", "-X", "PATCH", "repos/octo/demo/git/refs/heads/x", "-f", "sha=abc"),
            listOf("api", "-X", "DELETE", "repos/octo/demo/pulls/7/requested_reviewers", "-f", "reviewers[]=a"),
            listOf("-R", "octo/demo", "pr", "list"),
            listOf("--repo", "octo/demo", "auth", "status"),
        )) allowed(args)
        for (text in listOf(
            "gh auth status",
            "bash -c \"gh auth status\"",
            "bash -c \"gh pr list --repo octo/demo\"",
            "echo \"gh auth token is printed by gh auth token\"",
            "git log --oneline -3",
            "grep -rn 'gh repo delete' .",
            "gh api repos/octo/demo/issues/7/comments",
        )) assertNull(text, GhCommandGuard.lineRefusal(text))
    }

    // ---- the refusal carries the rule, never the argument (0 B of a token in the log) -------

    @Test fun aRefusalCarriesTheRuleAndNeverTheArgumentBack() {
        val secret = "ghp_SUPERSECRETtoken123"
        for (args in listOf(
            listOf("api", "-X", "DELETE", "repos/octo/demo", "-H", "Authorization: Bearer $secret"),
            listOf("repo", "delete", "octo/demo", "--token", secret),
            listOf("auth", "token"),
        )) {
            val why = refused(args)
            assertNotNull(args.toString(), why)
            assertTrue(why, secret !in why!!)
            assertTrue(why, "octo" !in why)
        }
    }

    // ---- the wiring: the shell text is judged before anything runs ----

    @Test fun aShellCommandTextIsJudgedBeforeTheShellRuns() {
        val core = java.io.File("src/main/java/kr/kivilab/appbot/CoreCommandGate.kt").readText()
        val guard = core.indexOf("GhCommandGuard.lineRefusal(line)")
        assertTrue("the static guard sits in ghRefusal", guard > 0)
        assertTrue("before the JS engine is asked",
            guard < core.indexOf("LongCommandGate.refusal({ ctx.assets.open(LongCommandGate.ASSET) }, line"))
        val shell = core.indexOf("fun shellGhRefusal(")
        assertTrue(shell > 0)
        val body = core.substring(shell, core.indexOf("private fun asset(", shell))
        assertTrue(body, body.contains("GhCommandGuard.ghCommands(text)"))
        assertTrue(body, body.contains("ghRefusal(ctx, GhCommandGuard.ghLine(args))"))

        val server = java.io.File("src/main/java/kr/kivilab/appbot/McpServer.kt").readText()
        val refusal = server.indexOf("CoreCommandGate.refusal(applicationContext, bundledLine ?: ")
        val shellGh = server.indexOf("CoreCommandGate.shellGhRefusal(applicationContext, shellCommand)")
        val dispatch = server.indexOf("\"exec\" -> return execCli(argv, exec)")
        assertTrue("shell text gate after the generic gate: $refusal < $shellGh", refusal in 1 until shellGh)
        assertTrue("and before dispatch: $shellGh < $dispatch", shellGh < dispatch)
        assertTrue(server, server.contains("val shellCommand = shell ?: execRun?.command"))
    }
}
