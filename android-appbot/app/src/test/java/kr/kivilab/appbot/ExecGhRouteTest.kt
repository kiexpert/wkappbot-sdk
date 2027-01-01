package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * `exec gh ...`: the bundled GitHub CLI (runtimes/bin/gh -> libwkt_gh.so) is the first tier of `exec <name>`, before
 * $HOME/bin, $HOME/.local/bin and the app launcher, and the harness judges it as a plain `gh ...` line before it runs.
 */
class ExecGhRouteTest {
    private fun home() = java.nio.file.Files.createTempDirectory("home").toFile()
    private fun lookup(home: File, vararg argv: String, bundled: Set<String> = ExecTool.DIRECT_BUNDLED) =
        ExecTool.bin(argv.toList(), home, bundled) { "// wasi shim\n" }

    private fun appSources(): List<File> = File("src/main/java/kr/kivilab/appbot").walkTopDown()
        .filter { it.extension == "kt" }.toList()
    private fun server(): String = appSources().first { it.name == "McpServer.kt" }.readText()

    @Test fun theBundledGhIsFirstBeforeHomeBinLocalBinAndTheAppLauncher() {
        val home = home()
        File(home, "bin").mkdirs()
        File(home, "bin/gh.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        File(home, ".local/bin").mkdirs()
        File(home, ".local/bin/gh.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        val gh = lookup(home, "exec", "gh", "pr", "list") as ExecTool.Parsed.Bundled
        assertEquals("gh", gh.name)
        assertEquals(listOf("pr", "list"), gh.args)
        // Without the bundle (another build) the $HOME/bin program answers as before: wasm, then XDG, then launcher.
        assertTrue(lookup(home, "exec", "gh", "pr", "list", bundled = emptySet()) is ExecTool.Parsed.Wasm)
        File(home, "bin/gh.wasm").delete()
        assertTrue(lookup(home, "exec", "gh", "pr", "list", bundled = emptySet()) is ExecTool.Parsed.Wasm)
        File(home, ".local/bin/gh.wasm").delete()
        assertNull(lookup(home, "exec", "gh", "pr", "list", bundled = emptySet()))
    }

    @Test fun everyBundledToolIsConnectedByDirectExec() {
        for (name in listOf("gh", "wkhippo", "jq", "rg", "yq", "fd", "fzf", "kubectl", "openssl", "ssh", "scp", "ssh-keygen", "zip",
            "less", "xz", "unxz", "xzcat", "zstd", "unzstd", "zstdcat", "sqlite3")) {
            val b = lookup(home(), "exec", name, "--version") as ExecTool.Parsed.Bundled
            assertEquals(name, b.name)
            assertEquals(listOf("--version"), b.args)
        }
        assertEquals(21, ExecTool.DIRECT_BUNDLED.size)
        // a name outside the bundled set, or a tool this build does not ship, keeps the old road: the app launcher answers
        assertNull(lookup(home(), "exec", "chrome"))
        assertNull(lookup(home(), "exec", "jq", "--version", bundled = emptySet()))
    }

    /** A search pattern, a query or a host is an argument value: the audit names the tool, and kubectl's and openssl's verb. */
    @Test fun theAuditOfTheOtherToolsNamesNoArgument() {
        fun said(name: String, vararg args: String) = ExecTool.bundledSummary(ExecTool.Parsed.Bundled(name, args.toList()))
        assertEquals("rg", said("rg", "private", "words"))
        assertEquals("sqlite3", said("sqlite3", "my.db", "select"))
        assertEquals("ssh", said("ssh", "host", "secret"))
        assertEquals("kubectl get", said("kubectl", "get", "secret"))
        assertEquals("openssl dgst", said("openssl", "dgst", "file"))
    }

    @Test fun aBundledCallKeepsItsArgumentsAndRefusesControlCharacters() {
        val gh = lookup(home(), "exec", "gh", "api", "-X", "DELETE", "repos/octo/demo", "-f", "body=a b", "") as ExecTool.Parsed.Bundled
        assertEquals(listOf("api", "-X", "DELETE", "repos/octo/demo", "-f", "body=a b", ""), gh.args)
        assertTrue((lookup(home(), "exec", "gh", "pr", "list", "x\u0001y") as ExecTool.Parsed.Refuse).message.contains("control character"))
        // parse-owned verbs are still parse's, never the bundled lookup
        assertNull(lookup(home(), "exec", "bash", "-c", "gh --version"))
        assertNull(lookup(home(), "exec", "node", "-e", "1"))
    }

    @Test fun theHarnessReadsAPlainGhLineNotAWkappbotExecLine() {
        assertEquals("gh pr list --repo octo/demo", ExecTool.bundledLine(ExecTool.Parsed.Bundled("gh", listOf("pr", "list", "--repo", "octo/demo"))))
        assertEquals("gh api -f 'body=it'\\''s done [skill: on-load]' repos/octo/demo/issues/7/comments",
            ExecTool.bundledLine(ExecTool.Parsed.Bundled("gh", listOf("api", "-f", "body=it's done [skill: on-load]", "repos/octo/demo/issues/7/comments"))))
        assertEquals("gh --version", ExecTool.bundledLine(ExecTool.Parsed.Bundled("gh", listOf("--version"))))
        // the words after the program name are exactly the arguments the harness gh risk floor (ghClass) reads
        val words = ExecTool.bundledLine(ExecTool.Parsed.Bundled("gh", listOf("repo", "delete", "octo/demo"))).split(" ")
        assertEquals(listOf("gh", "repo", "delete", "octo/demo"), words)
    }

    @Test fun theAuditSummaryNamesOnlyTheSubcommandAndNeverAnArgumentOrToken() {
        val token = "ghp_SUPERSECRETtoken123"
        val api = ExecTool.Parsed.Bundled("gh", listOf("api", "-H", "Authorization: Bearer $token", "repos/octo/demo/issues", "-f", "body=secret"))
        assertEquals("gh api", ExecTool.bundledSummary(api))
        assertFalse(ExecTool.bundledSummary(api).contains(token))
        assertFalse(ExecTool.bundledSummary(api).contains("octo"))
        assertFalse(ExecTool.bundledSummary(api).contains("secret"))
        assertEquals("gh auth status", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("gh", listOf("auth", "status"))))
        assertEquals("gh pr list", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("gh", listOf("pr", "list", "--limit", "5"))))
        assertEquals("gh", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("gh", listOf("--version"))))
        assertEquals("gh", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("gh", emptyList())))
    }

    /** The harness (generic refusal + the gh risk floor) runs on the bundled gh line before the bundled tool starts. */
    @Test fun execGhPassesTheHarnessBeforeTheBundledToolRuns() {
        val server = server()
        val bin = server.indexOf("ExecTool.bin(argv, home, bundled)")
        val refusal = server.indexOf("CoreCommandGate.refusal(applicationContext, bundledLine ?: ")
        val ghRefusal = server.indexOf("if ((exec as? ExecTool.Parsed.Bundled)?.name == \"gh\") bundledLine?.let { line ->")
        val dispatch = server.indexOf("\"exec\" -> return execCli(argv, exec)")
        assertTrue("bin lookup: $bin", bin > 0)
        assertTrue("refusal after lookup: $bin < $refusal", bin < refusal)
        assertTrue("gh risk floor after the refusal: $refusal < $ghRefusal", refusal < ghRefusal)
        assertTrue("dispatch after both gates: $ghRefusal < $dispatch", ghRefusal < dispatch)
        val ghLine = server.substring(ghRefusal, server.indexOf("}", ghRefusal) + 1)
        assertTrue(ghLine, ghLine.contains("CoreCommandGate.ghRefusal(applicationContext, line)"))
        val execCli = server.substring(server.indexOf("private fun execCli("), server.indexOf("private fun wasmShimText("))
        assertTrue(execCli, execCli.contains("is ExecTool.Parsed.Bundled -> ExecTool.runBundled(this, ex)"))
        // the bundled lookup only takes the names this build actually ships, and only the gh tier of today
        assertTrue(server, server.contains("RuntimeHost.bundledTools(applicationContext).filterTo(HashSet()) { it in ExecTool.DIRECT_BUNDLED }"))
        assertTrue(server, server.contains("if (exec is ExecTool.Parsed.Bundled && (raw !is JSONArray || (0 until raw.length()).any { raw.opt(it) !is String }))"))
    }

    @Test fun onlyOneCallerRunsABundledTool() {
        val callers = appSources().flatMap { f -> f.readLines().filter { "ExecTool.runBundled(" in it && "fun " !in it }.map { f.name } }
        assertEquals(listOf("McpServer.kt"), callers)
    }
}
