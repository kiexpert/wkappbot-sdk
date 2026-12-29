package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OwnerGitBindingsTest {
    private var n = 0
    private fun OwnerGitBindings.tick(vararg chosen: Pair<Long, String>) =
        enroll(chosen.toList(), { "lease-${++n}" }, { "owner-${++n}" })
    private val config = GitHubOwnerAuth.Config("Iv1.abcdef", 1, 2, setOf(1L, 2L, 3L))

    /** What a call for [repo] is told, with the facts the app stores. */
    private fun cause(all: OwnerGitBindings, repo: String, token: String = "ghu_" + "a".repeat(36)): SignInCause? {
        val entry = all.find(repo) ?: all.selected()
        return SignInCause.of(SignInCause.Companion.Saved(token, entry?.repo, entry?.id ?: 0, config.clientId, 1_000, 20_000),
            config, repo, 10_000)
    }

    @Test fun twoTickedWorkAndAnUntickedOneIsRefused() {
        val all = OwnerGitBindings.EMPTY.tick(1L to "o/a", 2L to "o/b")
        assertNull(cause(all, "o/a"))
        assertNull(cause(all, "o/b"))
        assertEquals(SignInCause.OTHER_REPOSITORY, cause(all, "o/c"))
        assertNotEquals(all.find("o/a")!!.lease, all.find("o/b")!!.lease)
        assertNotEquals(all.find("o/a")!!.branch, all.find("o/b")!!.branch)
        assertEquals("o/a", all.current)
        assertEquals("o/b", all.use("o/b")!!.selected()!!.repo)
        assertNull(all.use("o/c"))
        assertEquals(all, OwnerGitBindings.decode(all.encode()))
        assertNull(OwnerGitBindings.decode("{"))
    }

    @Test fun anOldSingleEnrollmentKeepsItsCheckoutAndBranch() {
        val old = OwnerGitBindings.single("o/a", 1, "work", true, null, "old-lease")
        assertNull(cause(old, "o/a"))
        val next = old.tick(2L to "o/b", 1L to "o/a")
        assertEquals("work" to "old-lease", next.find("o/a")!!.let { it.branch to it.lease })
        assertEquals("o/a", next.current)
        // a branch saved before exact names keeps its checkout folder
        val legacy = OwnerGitBindings.single("o/a", 1, "work", false, null, "old-lease").tick(1L to "o/a").find("o/a")!!
        assertEquals("work", legacy.legacy)
        assertEquals(false, legacy.exact)
        assertEquals(OwnerGitBindings.EMPTY, OwnerGitBindings.single(null, 0, null, false, null, null))
    }

    @Test fun untickingDropsItAndDisconnectLeavesNoAccess() {
        val all = OwnerGitBindings.EMPTY.tick(1L to "o/a", 2L to "o/b")
        val fewer = all.use("o/b")!!.tick(1L to "o/a")
        assertEquals(listOf("o/a"), fewer.entries.map { it.repo })
        assertEquals("o/a", fewer.current)
        // Disconnect removes the token; the branch names that stay are not access
        assertEquals(SignInCause.NOT_SIGNED_IN, cause(all, "o/a", token = ""))
        assertEquals(SignInCause.NOT_SIGNED_IN, cause(all, "o/b", token = ""))
    }
}
