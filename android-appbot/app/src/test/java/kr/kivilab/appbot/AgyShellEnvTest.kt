package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** agy looks up `bash` in its PATH: the child gets exec's environment with a `bash` that is the exec shell. */
class AgyShellEnvTest {
    private val dir: File = Files.createTempDirectory("agyenv").toFile()

    @Test fun aChildFindsBashInItsPathAndRunsIt() {
        val bin = File(dir, "shell-bin")
        PhoneShell.linkShell(bin, "/bin/false") // an earlier choice: the link is redone
        PhoneShell.linkShell(bin, "/bin/sh")
        val env = PhoneShell.environment(File(dir, "home"), dir, PhoneShell.path(bin, System.getenv("PATH"), dir.path), "/bin/sh")
        val run = AgyRuntime.run(
            listOf("/bin/sh", "-c", "command -v bash; bash -c 'echo ran'; echo \"\$SHELL \$TMPDIR \${BASH_ENV-unset}\""),
            File(dir, "work"), File(dir, "home"), 20_000, env = env + mapOf("BASH_ENV" to null), kill = {},
        )
        assertEquals(run.output, listOf(File(bin, "bash").path, "ran", "/bin/sh ${dir.path} unset"), run.output.trim().lines())
    }
}
