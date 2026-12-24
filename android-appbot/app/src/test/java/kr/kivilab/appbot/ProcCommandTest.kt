package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class ProcCommandTest {
    private fun build(vararg argv: String, cwd: String? = "/w", env: Map<String, String> = emptyMap(), input: String? = null) =
        ProcCommand.build(argv.toList(), cwd, "/w", env, input)

    @Test fun plainWordsStayAsTheGateReadsThem() {
        assertEquals("git commit --no-verify -m x", build("git", "commit", "--no-verify", "-m", "x"))
        assertEquals("echo 'hi there' 'it'\\''s' '\$HOME' ';'", build("echo", "hi there", "it's", "\$HOME", ";"))
        assertEquals("'A=1' x", build("A=1", "x"))
    }

    @Test fun aShellTextIsTheCommandItself() {
        assertEquals("echo a; echo b", build("/system/bin/sh", "-c", "echo a; echo b"))
        assertEquals("sh -c 'echo a' name", build("sh", "-c", "echo a", "name"))
    }

    @Test fun folderEnvironmentAndInputAreInTheJudgedText() {
        assertEquals("cd -- /data/x || exit 127\nexport B='2'\nprintf %s 'in' | cat",
            build("cat", cwd = "/data/x", env = mapOf("B" to "2"), input = "in"))
        assertEquals("printf %s 'x' | {\nread a; echo \$a\n}", build("sh", "-c", "read a; echo \$a", input = "x"))
    }

    @Test fun theLaunchersGoByTheirNames() {
        assertEquals("python3 -c 'print(1)'", build("/data/app/x/lib/arm64/libwkpython.so", "-c", "print(1)"))
    }

    @Test fun whatCannotBeShownToTheGateIsRefused() {
        for (key in listOf("LD_PRELOAD", "BASH_ENV", "ENV", "WK_PROC", "a b"))
            assertThrows(IllegalArgumentException::class.java) { build("id", env = mapOf(key to "1")) }
        assertThrows(IllegalArgumentException::class.java) { build("id", "a\u0000b") }
        assertThrows(IllegalArgumentException::class.java) { build("") }
    }
}
