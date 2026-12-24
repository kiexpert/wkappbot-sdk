package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class ExecToolTest {
    private fun run(vararg a: String) = ExecTool.parse(a.toList()) as ExecTool.Parsed.Run
    private fun refuse(vararg a: String) = (ExecTool.parse(a.toList()) as ExecTool.Parsed.Refuse).message

    @Test fun bashAndShTakeTheCommandTextAfterDashC() {
        assertEquals("echo hi", run("exec", "bash", "-c", "echo hi").command)
        assertEquals("echo hi && pwd", run("exec", "sh", "-c", "echo hi", "&&", "pwd").command)
        assertEquals("ls -la", run("EXEC", "BASH", "-c", "ls -la").command)
    }

    @Test fun aScriptFileOrABareShellIsRefusedBecauseItsContentWouldSkipTheHarness() {
        assertTrue(refuse("exec", "bash", "/sdcard/Documents/x.sh").contains("script file is refused"))
        assertTrue(refuse("exec", "bash").contains("usage"))
        assertTrue(refuse("exec", "bash", "-c").contains("usage"))
        assertTrue(refuse("exec", "bash", "-c", "  ").contains("usage"))
    }

    @Test fun interpretersThatAreNotInstalledAnswerUnsupportedAndNeverLaunchAnApp() {
        for (i in listOf("pwsh", "powershell", "py", "npm", "npx"))
            assertTrue(i, refuse("exec", i, "-c", "x").contains("not installed on the phone yet"))
    }

    private fun code(vararg a: String) = ExecTool.parse(a.toList()) as ExecTool.Parsed.Code

    @Test fun pythonAndNodeTakeTheirCodeAfterTheirOwnFlag() {
        assertEquals("print(1)", code("exec", "python3", "-c", "print(1)").code)
        assertEquals(Runtime.PYTHON, code("EXEC", "Python", "-c", "print(1)").runtime)
        assertEquals("console.log(1)", code("exec", "node", "-e", "console.log(1)").code)
        assertEquals("console.log(1)", code("exec", "node", "--eval", "console.log(1)").code)
    }

    @Test fun anyOtherWayIntoARuntimeIsRefused() {
        for (argv in listOf(listOf("exec", "python3"), listOf("exec", "python3", "-c"), listOf("exec", "python3", "-c", " "),
                listOf("exec", "python3", "-m", "http.server"), listOf("exec", "python3", "-"), listOf("exec", "node", "-p", "1"),
                listOf("exec", "node", "-c", "x"), listOf("exec", "node", "a.js", "b")))
            assertTrue(argv.toString(), ExecTool.parse(argv) is ExecTool.Parsed.Refuse)
    }

    @Test fun aScriptFileIsReadOnceAndThatTextIsWhatIsJudgedAndRun() {
        val dir = java.nio.file.Files.createTempDirectory("scripts").toFile()
        val file = java.io.File(dir, "a.py").apply { writeText("print('한글')\n") }
        val parsed = ExecTool.parse(listOf("exec", "python3", "a.py")) as ExecTool.Parsed.Script
        val loaded = ExecTool.load(parsed, dir) as ExecTool.Parsed.Code
        file.writeText("print('changed after it was judged')")
        assertEquals("print('한글')\n", loaded.code)
        assertEquals(listOf("exec", "python3", "-c", "print('한글')\n"), ExecTool.guardedArgv(loaded))
    }

    @Test fun aScriptTheHarnessCannotReadWholeIsRefused() {
        val dir = java.nio.file.Files.createTempDirectory("scripts").toFile()
        fun why(name: String) = (ExecTool.load(ExecTool.Parsed.Script(Runtime.NODE, name), dir) as ExecTool.Parsed.Refuse).message
        assertTrue(why("missing.js").contains("no such script file"))
        java.io.File(dir, "long.js").writeText("/".repeat(ExecTool.MAX_SCRIPT_BYTES + 1))
        assertTrue(why("long.js").contains("longer than"))
        java.io.File(dir, "binary.js").writeBytes(byteArrayOf(0x31, 0xff.toByte()))
        assertTrue(why("binary.js").contains("not UTF-8"))
        java.io.File(dir, "nul.js").writeBytes(byteArrayOf(0x31, 0, 0x31))
        assertTrue(why("nul.js").contains("not text"))
        java.io.File(dir, "exact.js").writeText("/".repeat(ExecTool.MAX_SCRIPT_BYTES))
        assertTrue(ExecTool.load(ExecTool.Parsed.Script(Runtime.NODE, "exact.js"), dir) is ExecTool.Parsed.Code)
    }

    @Test fun anythingElseIsStillTheAppLauncher() {
        assertNull(ExecTool.parse(listOf("exec", "com.android.settings")))
        assertNull(ExecTool.parse(listOf("exec", "Settings")))
        assertNull(ExecTool.parse(listOf("exec")))
        assertNull(ExecTool.parse(listOf("app", "launch", "bash")))
    }

    @Test fun theBashShimIsAFunctionOverTheSystemShell() {
        assertEquals("bash() { /system/bin/sh \"\$@\"; }; ", ExecTool.SHIM)
    }
}
