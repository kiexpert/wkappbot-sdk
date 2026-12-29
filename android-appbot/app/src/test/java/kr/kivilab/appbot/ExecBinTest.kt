package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/** `exec <name> [args...]` for a program in $HOME/bin (ExecTool.bin / wasmProgram / guardedWasmArgv). */
class ExecBinTest {
    private val shim = "// wasi shim\n"
    private fun home() = java.nio.file.Files.createTempDirectory("home").toFile()
    private fun bin(home: File) = File(home, "bin").apply { mkdirs() }
    private fun wasmFile(home: File, name: String = "wkhush", bytes: ByteArray = byteArrayOf(0, 97, 115, 109, 1, 0, 0, 0)) =
        File(bin(home), "$name.wasm").apply { writeBytes(bytes) }
    private fun lookup(home: File, vararg argv: String, shimText: String? = shim) =
        ExecTool.bin(argv.toList(), home) { shimText }

    private fun digest(file: File): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun aPathIsRefusedAndNeverLooksUpAFile() {
        val home = home()
        wasmFile(home)
        for (name in listOf("../wkhush", "a/wkhush", "/bin/wkhush", "..", ".", "a\\b"))
            assertTrue(name, lookup(home, "exec", name) is ExecTool.Parsed.Refuse)
    }

    @Test fun aNameThatIsNotOneIsLeftToTheAppLauncherAndNeverLookedUp() {
        val home = home()
        wasmFile(home)
        for (name in listOf("설정", "wkhush+1", "wkhush:x", "wkhush w")) assertNull(name, lookup(home, "exec", name))
        // a package name is still the app launcher's: it simply has no such file in bin
        assertNull(lookup(home, "exec", "com.android.settings"))
        assertNull(lookup(home, "exec", "Settings"))
        assertNull(lookup(home))
        assertNull(lookup(home, "app", "wkhush"))
    }

    @Test fun theXdgLocalBinFolderIsTheFallbackAfterBin() {
        val home = home()
        val xdg = File(home, ".local/bin").apply { mkdirs() }
        File(xdg, "wkhush.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        // nothing in $HOME/bin: the XDG folder answers
        val wasm = lookup(home, "exec", "wkhush", "version") as ExecTool.Parsed.Wasm
        assertTrue(wasm.code, wasm.code.contains("process.env.HOME + \"/.local/bin/wkhush.wasm\", \"wkhush\", [\"version\"]"))
        assertEquals(digest(File(xdg, "wkhush.wasm")).take(12), wasm.sha256)
        // $HOME/bin answers first
        wasmFile(home, "wkhush", byteArrayOf(0, 97, 115, 109, 2))
        val first = lookup(home, "exec", "wkhush", "version") as ExecTool.Parsed.Wasm
        assertTrue(first.code, first.code.contains("process.env.HOME + \"/bin/wkhush.wasm\""))
        // a .js in $HOME/bin still beats a .wasm in the XDG folder, and a .js in the XDG folder goes the script road
        File(home, "bin/wkhush.wasm").delete()
        File(home, "bin/wkhush.js").writeText("console.log(1)")
        assertTrue(lookup(home, "exec", "wkhush") is ExecTool.Parsed.Script)
        File(home, "bin/wkhush.js").delete()
        File(xdg, "wkhush.wasm").delete()
        File(xdg, "wkhush.js").writeText("console.log(2)")
        val script = lookup(home, "exec", "wkhush") as ExecTool.Parsed.Script
        assertEquals(File(xdg, "wkhush.js").canonicalPath, script.path)
        // a link out of the XDG folder is refused
        File(xdg, "wkhush.js").delete()
        val outside = File(home, "out.js").apply { writeText("x") }
        java.nio.file.Files.createSymbolicLink(File(xdg, "wkhush.js").toPath(), outside.toPath())
        val refused = lookup(home, "exec", "wkhush") as ExecTool.Parsed.Refuse
        assertTrue(refused.message, refused.message.contains("outside \$HOME/.local/bin"))
    }

    @Test fun noFileInBinKeepsTheAppLauncherAndNoBinFolderIsFine() {
        val home = home()
        assertNull(lookup(home, "exec", "wkhush"))
        bin(home)
        assertNull(lookup(home, "exec", "wkhush"))
        assertNull(lookup(home, "exec", "wkhush", "x\u0001y"))
    }

    @Test fun theVerbsParseOwnsAreNeverLookedUpInBin() {
        val home = home()
        for (name in listOf("node", "python3", "python", "bash", "sh", "npm")) wasmFile(home, name)
        for (name in listOf("node", "python3", "python", "bash", "sh", "npm")) assertNull(name, lookup(home, "exec", name))
    }

    @Test fun aWasmFileBecomesTheNodeProgramWithShimPathAndArguments() {
        val home = home()
        val file = wasmFile(home)
        val wasm = lookup(home, "exec", "wkhush", "version", "--x", "q\"uote\\slash") as ExecTool.Parsed.Wasm
        assertEquals("wkhush", wasm.name)
        assertEquals(listOf("version", "--x", "q\"uote\\slash"), wasm.args)
        assertEquals(digest(file).take(12), wasm.sha256)
        assertEquals(12, wasm.sha256.length)
        assertTrue(wasm.code, wasm.code.contains(";wkWasiRun(process.env.HOME + \"/bin/wkhush.wasm\", \"wkhush\", [\"version\",\"--x\",\"q\\\"uote\\\\slash\"])"))
        assertTrue(wasm.code, wasm.code.contains("process.exitCode = c"))
        assertTrue(wasm.code, wasm.code.contains("process.exitCode = 99"))
        assertEquals(listOf("exec", "node", "-e", wasm.code), ExecTool.guardedWasmArgv(wasm))
    }

    @Test fun wasmBeatsJsAndJsBeatsMjs() {
        val home = home()
        val jar = bin(home)
        File(jar, "thing.wasm").writeBytes(byteArrayOf(0, 97, 115, 109))
        File(jar, "thing.js").writeText("console.log(1)")
        File(jar, "thing.mjs").writeText("console.log(1)")
        assertTrue(lookup(home, "exec", "thing") is ExecTool.Parsed.Wasm)
        File(jar, "thing.wasm").delete()
        assertTrue(lookup(home, "exec", "thing") is ExecTool.Parsed.Script)
        File(jar, "thing.js").delete()
        assertTrue(lookup(home, "exec", "thing") is ExecTool.Parsed.Script)
    }

    @Test fun aJsFileGoesThroughTheJudgedScriptRoad() {
        val home = home()
        val file = File(bin(home), "hello.js").apply { writeText("console.log('hi')\n") }
        val script = lookup(home, "exec", "hello", "a", "b") as ExecTool.Parsed.Script
        assertEquals(Runtime.NODE, script.runtime)
        assertEquals(file.canonicalPath, script.path)
        assertEquals(listOf("a", "b"), script.args)
        val loaded = ExecTool.load(script, home, home, home) as ExecTool.Parsed.Code
        assertEquals("console.log('hi')\n", loaded.code)
        assertEquals(listOf("exec", "node", "-e", "console.log('hi')\n", "a", "b"), ExecTool.guardedArgv(loaded))
    }

    @Test fun aLinkThatLeavesBinIsRefused() {
        val home = home()
        val outside = File(home, "outside.wasm").apply { writeBytes(byteArrayOf(0, 97, 115, 109)) }
        java.nio.file.Files.createSymbolicLink(File(bin(home), "wkhush.wasm").toPath(), outside.toPath())
        val refused = lookup(home, "exec", "wkhush") as ExecTool.Parsed.Refuse
        assertTrue(refused.message, refused.message.contains("outside \$HOME/bin"))
    }

    @Test fun aControlCharacterInAnArgumentIsRefusedAndAnEmptyOneStays() {
        val home = home()
        wasmFile(home)
        assertTrue((lookup(home, "exec", "wkhush", "x\u0001y") as ExecTool.Parsed.Refuse).message.contains("control character"))
        val wasm = lookup(home, "exec", "wkhush", "") as ExecTool.Parsed.Wasm
        assertTrue(wasm.code, wasm.code.contains("[\"\"]"))
    }

    @Test fun anEmptyOrOversizeModuleAndAMissingShimAreRefused() {
        val home = home()
        val file = wasmFile(home)
        file.writeBytes(ByteArray(0))
        assertTrue((lookup(home, "exec", "wkhush") as ExecTool.Parsed.Refuse).message.contains("empty or larger"))
        RandomAccessFile(file, "rw").use { it.setLength(ExecTool.MAX_WASM_BYTES + 1L) }
        assertTrue((lookup(home, "exec", "wkhush") as ExecTool.Parsed.Refuse).message.contains("empty or larger"))
        wasmFile(home)
        assertTrue((lookup(home, "exec", "wkhush", shimText = null) as ExecTool.Parsed.Refuse).message.contains("no WASI shim"))
    }
}
