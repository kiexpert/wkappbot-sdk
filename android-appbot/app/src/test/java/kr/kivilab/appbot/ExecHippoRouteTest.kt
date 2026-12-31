package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `exec wkhippo ...`: the bundled read-only session reader (runtimes/bin/wkhippo -> libwkhippo.so, HippoBroker.kt) is
 * a direct bundled tool like gh — looked up before $HOME/bin, judged as a plain `wkhippo ...` line, and never given the
 * GitHub token path.
 */
class ExecHippoRouteTest {
    private fun home() = java.nio.file.Files.createTempDirectory("home").toFile()
    private fun lookup(home: File, vararg argv: String, bundled: Set<String> = ExecTool.DIRECT_BUNDLED) =
        ExecTool.bin(argv.toList(), home, bundled) { "// wasi shim\n" }

    @Test fun theBundledWkhippoIsFirstBeforeHomeBinAndTheAppLauncher() {
        val home = home()
        File(home, "bin").mkdirs()
        File(home, "bin/wkhippo.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        val b = lookup(home, "exec", "wkhippo", "stats") as ExecTool.Parsed.Bundled
        assertEquals("wkhippo", b.name)
        assertEquals(listOf("stats"), b.args)
        // without the bundle (another build) the $HOME/bin program answers as before
        assertTrue(lookup(home, "exec", "wkhippo", "stats", bundled = emptySet()) is ExecTool.Parsed.Wasm)
        assertTrue(ExecTool.DIRECT_BUNDLED.containsAll(setOf("gh", "wkhippo")))
        // a bare `exec wkhippo` is the bundled tool too: it answers its own usage
        assertTrue(lookup(home, "exec", "wkhippo") is ExecTool.Parsed.Bundled)
        assertTrue((lookup(home, "exec", "wkhippo", "search", "a\u0001b") as ExecTool.Parsed.Refuse).message.contains("control character"))
    }

    @Test fun theHarnessReadsAPlainWkhippoLineAndTheAuditNeverCarriesTheQuery() {
        assertEquals("wkhippo list --limit 5", ExecTool.bundledLine(ExecTool.Parsed.Bundled("wkhippo", listOf("list", "--limit", "5"))))
        assertEquals("wkhippo search 'hello world'", ExecTool.bundledLine(ExecTool.Parsed.Bundled("wkhippo", listOf("search", "hello world"))))
        val search = ExecTool.Parsed.Bundled("wkhippo", listOf("search", "private", "words", "--limit", "5"))
        assertEquals("wkhippo search", ExecTool.bundledSummary(search))
        assertFalse(ExecTool.bundledSummary(search).contains("private"))
        assertEquals("wkhippo list", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("wkhippo", listOf("list", "--offset", "3"))))
        assertEquals("wkhippo", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("wkhippo", emptyList())))
        // gh keeps its two subcommand words
        assertEquals("gh pr list", ExecTool.bundledSummary(ExecTool.Parsed.Bundled("gh", listOf("pr", "list", "--limit", "5"))))
    }

    @Test fun wkhippoNeverTakesTheGhTokenRoad() {
        val sources = File("src/main/java/kr/kivilab/appbot").walkTopDown().filter { it.extension == "kt" }.toList()
        val exec = sources.first { it.name == "ExecTool.kt" }.readText()
        val runBundled = exec.substring(exec.indexOf("fun runBundled("), exec.indexOf("fun runWasm("))
        assertTrue(runBundled, runBundled.contains("if (b.name == \"gh\")"))
        assertTrue(runBundled, runBundled.contains("val program = RuntimeHost.bundledTool(ctx, b.name)"))
        // the same source ships the client: prepare.py compiles libwkhippo.so and registers bin/wkhippo like sqlite3
        val prepare = File("../runtimes/prepare.py").readText()
        assertTrue(prepare, prepare.contains("libwkhippo.so"))
        assertTrue(prepare, prepare.contains("index[\"tools\"][abi][\"bin/wkhippo\"] = \"libwkhippo.so\""))
        val client = File("../runtimes/wkcli.c").readText()
        assertTrue(client, client.contains("WKCLI_ENV"))
        assertTrue(client, client.contains("WKHIPPO_SOCKET"))
    }

    @Test fun theBrokerAnswersThroughHippoCoreAndFailsClosed() {
        val root = java.nio.file.Files.createTempDirectory("hippo-broker").toFile()
        val (text, failed) = HippoBroker.answer(listOf("-", "help")) { argv, key -> HippoCore.run(root, argv, key) }
        assertEquals(HippoCore.USAGE to false, text to failed)
        // an exception inside the reader is a failed answer, never a crash of the socket thread
        val (err, bad) = HippoBroker.answer(listOf("-", "list")) { _, _ -> throw IllegalStateException("boom") }
        assertTrue(bad)
        assertTrue(err, err.contains("could not read"))
    }
}
