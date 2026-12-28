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
                listOf("exec", "node", "-c", "x"), listOf("exec", "node", "-p", "a.js")))
            assertTrue(argv.toString(), ExecTool.parse(argv) is ExecTool.Parsed.Refuse)
    }

    @Test fun aScriptTakesItsArgumentsAndTheyAreJudgedWithItsText() {
        val dir = java.nio.file.Files.createTempDirectory("scripts").toFile()
        val file = java.io.File(dir, "a.js").apply { writeText("console.log(process.argv)") }
        val parsed = ExecTool.parse(listOf("exec", "node", "a.js", "b", "-x", "c d", "")) as ExecTool.Parsed.Script
        assertEquals(listOf("b", "-x", "c d", ""), parsed.args)
        val loaded = ExecTool.load(parsed, dir) as ExecTool.Parsed.Code
        assertEquals(listOf("b", "-x", "c d", ""), loaded.args)
        assertEquals(file.canonicalPath, loaded.file)
        assertEquals(listOf("exec", "node", "-e", "console.log(process.argv)", "b", "-x", "c d", ""), ExecTool.guardedArgv(loaded))
    }

    @Test fun aScriptWithNoArgumentsIsJudgedAsBefore() {
        val dir = java.nio.file.Files.createTempDirectory("scripts").toFile()
        java.io.File(dir, "a.py").writeText("print(1)")
        val loaded = ExecTool.load(ExecTool.parse(listOf("exec", "python3", "a.py")) as ExecTool.Parsed.Script, dir) as ExecTool.Parsed.Code
        assertTrue(loaded.args.isEmpty())
        assertEquals(listOf("exec", "python3", "-c", "print(1)"), ExecTool.guardedArgv(loaded))
    }

    @Test fun aControlCharacterInAnArgumentIsRefusedAndTheArgumentsKeepAnEmptyOne() {
        assertTrue(refuse("exec", "python3", "a.py", "x\u0001y").contains("control character"))
        assertEquals("\u0001b\u0001", ExecTool.encodeArgs(listOf("b", "")))
        assertEquals("", ExecTool.encodeArgs(emptyList()))
    }

    @Test fun aScriptOfTwoMegabytesIsRefusedBeforeItIsJudged() {
        val dir = java.nio.file.Files.createTempDirectory("scripts").toFile()
        java.io.File(dir, "big.py").writeBytes(ByteArray(2 * 1024 * 1024) { 0x31 })
        val why = (ExecTool.load(ExecTool.Parsed.Script(Runtime.PYTHON, "big.py"), dir) as ExecTool.Parsed.Refuse).message
        assertTrue(why, why.contains("longer than"))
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

    @Test fun theDefaultWorkFolderIsAPrivateFolderUnderHomeEvenWhenDocumentsIsWritable() {
        val files = java.nio.file.Files.createTempDirectory("files").toFile()
        val work = ExecTool.pickWorkDir(files)
        assertEquals(java.io.File(files, "work/home/work"), work)
        assertTrue(work.isDirectory)
    }

    @Test fun homeIsAFolderOfTheUsersOwnUnderFilesWorkAndItsScriptsRun() {
        val data = java.nio.file.Files.createTempDirectory("data").toFile()
        val files = java.io.File(data, "files").apply { mkdirs() }
        val home = ExecTool.home(files)
        assertEquals(java.io.File(files, "work/home"), home)
        assertTrue(home.isDirectory)
        java.io.File(home, "mine.py").writeText("print(1)")
        java.io.File(files, "other.py").writeText("print(2)")
        val documents = java.nio.file.Files.createTempDirectory("documents").toFile()
        fun load(path: java.io.File) = ExecTool.load(ExecTool.Parsed.Script(Runtime.PYTHON, path.path), documents, data, home)
        assertTrue(load(java.io.File(home, "mine.py")) is ExecTool.Parsed.Code)
        assertTrue((load(java.io.File(files, "other.py")) as ExecTool.Parsed.Refuse).message.contains("private files"))
    }

    @Test fun theAppsPrivateFilesAreNotScripts() {
        val data = java.nio.file.Files.createTempDirectory("data").toFile()
        val work = java.io.File(data, "files/work").apply { mkdirs() }
        java.io.File(data, "shared_prefs").mkdirs()
        java.io.File(data, "shared_prefs/secret.xml").writeText("dummy")
        java.io.File(work, "ok.py").writeText("print(1)")
        fun load(path: String) = ExecTool.load(ExecTool.Parsed.Script(Runtime.PYTHON, path), work, data)
        for (path in listOf("../../shared_prefs/secret.xml", java.io.File(data, "shared_prefs/secret.xml").path))
            assertTrue(path, (load(path) as ExecTool.Parsed.Refuse).message.contains("private files"))
        assertTrue(load("ok.py") is ExecTool.Parsed.Code)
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
