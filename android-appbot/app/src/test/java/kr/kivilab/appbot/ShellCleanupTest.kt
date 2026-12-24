package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

/** The end-of-call cleanup against processes that change while they are being read: the call ends as its job is still starting. */
class ShellCleanupTest {
    private class State(val line: String, val env: String, val session: Int, val group: Int = SHELL)

    /** One process that moves to its next state after each file read, starting [lead] reads late. */
    private class Changing(private val states: List<State>, private val lead: Int = 0) : ShellProcess.Proc {
        private var reads = 0
        var killed = false
        override fun pids() = if (killed) emptyList() else listOf(JOB)
        override fun read(pid: Int, file: String): String {
            val s = states[(reads++ - lead).coerceIn(0, states.size - 1)]
            return when (file) {
                "cmdline" -> s.line
                "environ" -> s.env
                else -> "$pid (x) S 1 ${s.group} ${s.session} 0"
            }
        }
    }

    private fun argv(vararg words: String) = words.joinToString("") { it + "\u0000" }
    private val shellLine = argv("/lib/libwksh.so", "-c", "setsid sleep 9 & echo started")
    private val marked = "WKSH_CALL=m\u0000"
    private val kept = marked + "WKSH_KEEP=1\u0000"

    private fun killed(states: List<State>, lead: Int = 0): Boolean {
        val proc = Changing(states, lead)
        ShellProcess.killTree(ShellProcess.Call("m", SHELL, 1, SHELL, shellLine), { proc.killed = true }, proc)
        return proc.killed
    }

    private fun neverKilled(states: List<State>) {
        for (lead in 0..6) assertFalse("changing after $lead reads", killed(states, lead))
    }

    @Test fun aSetsidJobSurvivesWheneverItChanges() = neverKilled(listOf(
        State(argv("setsid", "sleep", "9"), marked, SHELL),
        State(argv("sleep", "9"), marked, JOB, JOB)))

    @Test fun aNohupJobSurvivesWheneverItChanges() = neverKilled(listOf(
        State(argv("/system/bin/sh", "/bin/nohup", "sleep", "9"), marked, SHELL),
        State(argv("sleep", "9"), kept, SHELL)))

    @Test fun aForkedShellThatHasNotExecdYetIsGivenTheTimeTo() {
        val forked = State(shellLine, marked, SHELL)
        assertFalse(killed(List(30) { forked } + State(argv("setsid", "sleep", "9"), marked, SHELL) + State(argv("sleep", "9"), marked, JOB, JOB)))
    }

    @Test fun aProcessCaughtInTheMiddleOfExecIsLookedAtAgain() =
        assertFalse(killed(listOf(State(argv("/system/bin/sh", "/bin/nohup"), marked, SHELL), State("", "", SHELL), State("", "", SHELL),
            State("", "", SHELL), State(argv("sleep", "9"), kept, SHELL))))

    @Test fun plainJobsAndSubshellsStillEnd() {
        assertTrue(killed(listOf(State(argv("sleep", "9"), marked, SHELL))))
        assertTrue(killed(listOf(State(shellLine, marked, SHELL)))) // a subshell that stays one
    }

    private companion object {
        const val SHELL = 500
        const val JOB = 501
    }
}
