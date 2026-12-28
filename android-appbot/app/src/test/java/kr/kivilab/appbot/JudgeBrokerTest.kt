package kr.kivilab.appbot

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The judge socket takes one command and nothing else, and has no way to run it. */
class JudgeBrokerTest {
    @Test fun onlyOneJsonStringIsRead() {
        assertEquals("echo \"a\"\nls", JudgeBroker.parse("""judge "echo \"a\"\nls""""))
        for (line in listOf("", "judge ", "judge ls", "\"ls\"", "judge {\"argv\":[\"ls\"]}", "judge \"ls\" \"rm\"",
            "judge \"ls\",\"judge\":\"rm\"", "judge \"ls", "{\"argv\":[\"id\"]}")) {
            assertNull(line, JudgeBroker.parse(line))
        }
    }

    @Test fun theJudgeCannotRunAnything() {
        val source = File("src/main/java/kr/kivilab/appbot/JudgeBroker.kt").readText()
        for (runner in listOf("ExecTool", "ProcessBuilder", "ShellTool", "Runtime.getRuntime")) assertFalse(runner, runner in source)
    }
}
