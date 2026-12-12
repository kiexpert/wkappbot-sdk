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
        for (i in listOf("python", "python3", "pwsh", "powershell", "npm", "node"))
            assertTrue(i, refuse("exec", i, "-c", "x").contains("not installed on the phone yet"))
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
