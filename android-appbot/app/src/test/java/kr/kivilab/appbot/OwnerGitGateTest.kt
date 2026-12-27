package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class OwnerGitGateTest {
    private fun gated(vararg a: String) = OwnerGitGate.needsOptIn(listOf("git", *a))

    @Test fun statusAnswersWithoutTheWriteOptIn() = assertFalse(gated("status"))

    @Test fun readVerbsAnswerWithoutTheWriteOptIn() {
        assertFalse(gated("log", "-n", "5")); assertFalse(gated("branch"))
        assertFalse(gated("show", "abc1234", "--stat")); assertFalse(gated("diff", "--stat"))
    }

    @Test fun everyWriteVerbStillNeedsTheOptIn() {
        for (verb in listOf("login", "branch-create", "file-write", "file-edit", "commit", "push"))
            assertTrue(verb, gated(verb))
    }
}
