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
    }
}
