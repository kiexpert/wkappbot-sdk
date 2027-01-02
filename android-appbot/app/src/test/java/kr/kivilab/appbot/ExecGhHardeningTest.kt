package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ExecGhHardeningTest {
    private val token = "ghu_" + "a".repeat(36)
    private fun words(line: String) = line.split(' ')

    @Test fun onlyKnownBuiltInCommandsCarryTheToken() {
        for (line in listOf("api user", "pr list", "-R o/r issue list", "auth status", "release view v1"))
            assertTrue(line, ExecGhAuth.mayCarryToken(words(line)))
        for (line in listOf("alias set p x", "p", "extension install o/r", "config set pager x", "codespace ssh", "browse", "completion",
            "auth token", "auth -u someone token", "auth setup-git"))
            assertFalse(line, ExecGhAuth.mayCarryToken(words(line)))
        assertNotNull(ExecGhAuth.argsRefusal(words("auth -u someone token")))
        assertNotNull(ExecGhAuth.argsRefusal(words("auth --user someone token")))
    }

    @Test fun ofGhEventOnlyListenCarriesTheTokenAndItNeedsTheOwnersApproval() {
        val listen = words("event listen --resource https://github.com/o/r/pull/1 --event com.github.pull_request.state.changed.v1")
        assertTrue(ExecGhAuth.mayCarryToken(listen))
        // It creates a subscription on the account, so it is a write: asked for without the approval, and not read-only.
        assertTrue(ExecGhAuth.writes(listen))
        assertNull(ExecGhAuth.writeRefusal(listen))
        assertEquals(ExecGhAuth.Gate.ASK_OWNER, ExecGhAuth.ownerGate(listen, false))
        assertEquals(ExecGhAuth.Gate.WITH_SIGN_IN, ExecGhAuth.ownerGate(listen, true))
        assertEquals(ExecGhAuth.Gate.WITHOUT_SIGN_IN, ExecGhAuth.ownerGate(words("event listen --help"), true))
        for (line in listOf("event", "event other", "event subscription list", "event subscription delete x",
            "event --resource listen subscription delete x", "event -x listen", "-R o/r event listen", "event Listen",
            "extension exec event listen")) {
            assertFalse(line, ExecGhAuth.mayCarryToken(words(line)))
            assertEquals(line, ExecGhAuth.Gate.WITHOUT_SIGN_IN, ExecGhAuth.ownerGate(words(line), true))
        }
    }

    @Test fun discussionAndAttestationCarryTheSignInAndReadingFormsAreReads() {
        for (line in listOf("discussion list", "discussion view 1", "attestation verify f -o github", "attestation download f -R o/r",
            "attestation trusted-root", "release verify v1", "release verify-asset v1 a.zip", "repo read-file README.md",
            "repo read-dir src", "repo autolink list", "repo autolink view 1", "repo deploy-key list", "repo gitignore list",
            "repo license view mit", "issue artifact list 1", "issue -R o/r artifact view 1", "issue artifact download 1")) {
            assertTrue(line, ExecGhAuth.mayCarryToken(words(line)))
            assertFalse(line, ExecGhAuth.writes(words(line)))
            assertEquals(line, ExecGhAuth.Gate.WITH_SIGN_IN, ExecGhAuth.ownerGate(words(line), true))
        }
        // The same words elsewhere, a flag in between, or another third word stay writes that ask the owner.
        for (line in listOf("discussion create -t x", "discussion comment 1 --delete", "repo autolink create a b", "repo autolink delete 1",
            "repo deploy-key add k", "repo autolink", "repo autolink -x list", "issue artifact edit 1", "secret verify", "run read-file x",
            "attestation other"))
            assertEquals(line, ExecGhAuth.Gate.ASK_OWNER, ExecGhAuth.ownerGate(words(line), false))
    }

    @Test fun deletesMutationsAndFileBodiesDoNotRunWithTheSignIn() {
        for (line in listOf("api -X DELETE repos/o/r", "api -XDELETE repos/o/r", "api -iX DELETE repos/o/r", "api -X=DELETE repos/o/r",
            "api --method=delete repos/o/r", "api --method Delete repos/o/r", "api repos/o/r -iXdelete",
            "api graphql -f query=mutation{x}", "api graphql -F query=@q.graphql", "api graphql --input body.json",
            "release delete v1", "secret delete X", "repo delete o/r", "release delete-asset v1 a", "-R o/r label delete x"))
            assertNotNull(line, ExecGhAuth.writeRefusal(words(line)))
        for (line in listOf("api repos/o/r", "api -X GET repos/o/r", "api -X=GET repos/o/r", "api graphql -f query=query{viewer{login}}",
            "api -X POST repos/o/r/issues -f title=t", "pr list", "release view v1"))
            assertNull(line, ExecGhAuth.writeRefusal(words(line)))
    }

    @Test fun theTokenGhSeesOnlyItsOwnEmptyFoldersAndAnEmptyPath() {
        val root = Files.createTempDirectory("gh").toFile()
        val env = ExecGhHome.isolate(mapOf("HOME" to "/shared", "PATH" to "/shared/bin", "SHELL" to "/bin/sh", "TMPDIR" to "/t"), root)
        for (name in listOf("HOME", "GH_CONFIG_DIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "PATH")) {
            val dir = java.io.File(env.getValue(name)!!)
            assertEquals(name, root, dir.parentFile)
            assertEquals(name, 0, dir.list()!!.size)
        }
        assertNull(env["SHELL"]); assertNull(env["WKAPPBOT_CLI_SOCKET"]); assertEquals("/t", env["TMPDIR"])
    }

    @Test fun theTokenIsMaskedInBothStreamsAlsoWhenTheCapCutsIt() {
        val out = ExecGhAuth.mask(JSONObject().put("stdout", "a $token b $token").put("stderr", "x " + token.take(20))
            .put("stderrTruncated", true).put("stdoutTruncated", false), token)
        assertEquals("a [token] b [token]", out.getString("stdout"))
        assertEquals("x [token]", out.getString("stderr"))
        val kept = ExecGhAuth.mask(JSONObject().put("stdout", "ends ghu_aa").put("stdoutTruncated", false), token)
        assertEquals("ends ghu_aa", kept.getString("stdout"))
        assertTrue(ExecGhAuth.mask(JSONObject().put("stderr", "exec: \"git\": executable file not found in \$PATH"), token)
            .getString("note").contains("-R owner/name"))
        assertTrue(ExecGhAuth.mask(JSONObject().put("stderr", "unable to find git executable in PATH; please install git before retrying"), token)
            .getString("note").contains("repos/OWNER/REPO/pulls"))
    }

    @Test fun aWriteIsKnownByWhatItDoesAndNeedsTheOwnersApproval() {
        fun a(line: String) = line.split(' ')
        for (line in listOf("pr merge 1", "release create v1", "secret set NAME", "issue create -t x", "pr -R o/r merge 1",
            "api -X PUT repos/o/r/pulls/1/merge", "api -iX DELETE repos/o/r", "api -X=DELETE repos/o/r", "api --method=patch repos/o/r",
            "api repos/o/r/issues -f title=x", "api repos/o/r/issues -ftitle=x", "api repos/o/r/issues --input body.json",
            "api graphql -f query=mutation{x}", "api graphql -F query=@q.graphql", "pr --unknown list merge"))
            assertEquals(line, ExecGhAuth.Gate.ASK_OWNER, ExecGhAuth.ownerGate(a(line), false))
        for (line in listOf("pr list", "pr -R o/r view 1", "run watch 5", "secret list", "search issues x", "auth status",
            "api user", "api -X GET search/issues -f q=x", "api repos/o/r --jq .name", "api graphql -f query=query{viewer{login}}",
            "release create --help"))
            assertEquals(line, ExecGhAuth.Gate.WITHOUT_SIGN_IN, ExecGhAuth.ownerGate(a(line), false))
        assertEquals(ExecGhAuth.Gate.WITH_SIGN_IN, ExecGhAuth.ownerGate(a("release create v1"), true))
        assertEquals(ExecGhAuth.Gate.WITH_SIGN_IN, ExecGhAuth.ownerGate(a("pr list"), true))
        assertEquals(ExecGhAuth.Gate.WITHOUT_SIGN_IN, ExecGhAuth.ownerGate(a("alias set x y"), true))
        // The server asks with the same approval the github_* writes read, before the tool can start.
        val server = java.io.File("src/main/java/kr/kivilab/appbot/McpServer.kt").readText()
        val gate = server.indexOf("ExecGhAuth.ownerGate(b.args, BuildConfig.OWNER_GIT_RELEASE && ownerGitOAuth)")
        assertTrue("$gate", gate > 0 && gate < server.indexOf("\"exec\" -> return execCli(argv, exec)"))
        // What can never run is refused before anyone is asked.
        for (line in listOf("auth token", "auth login")) assertNotNull(line, ExecGhAuth.argsRefusal(a(line)))
        val refusal = server.indexOf("ExecGhAuth.argsRefusal(b.args)")
        assertTrue("$refusal $gate", refusal > 0 && refusal < gate)
    }
}
