package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class OwnerGitBranchTest {
    @Test fun normalBranchNamesAreNotRewritten() {
        for (name in listOf("main", "feature/my-change", "release/v1.2.3", "owner-desk")) {
            assertTrue(name, OwnerGitBranch.valid(name))
            assertEquals(name, OwnerGitBranch.stored(name, true))
        }
    }

    @Test fun unsafeRefExpressionsAreNotBranchNames() {
        for (name in listOf("", "@", "-option", "a:b", "a..b", "a@{1}", "a b",
            "../main", "a//b", "a.lock", "a/.b", "a/b.", "a\\b", "+a:b", "a\u0000b")) {
            assertFalse(name, OwnerGitBranch.valid(name))
        }
    }

    @Test fun oldEnrollmentsKeepTheirOriginalBranchAndSeparateCheckout() {
        assertEquals("appbot-test/proof", OwnerGitBranch.stored("proof", false))
        assertNotEquals(OwnerGitBranch.storageKey("proof"), OwnerGitBranch.storageKey("appbot-test/proof"))
        assertNull(OwnerGitBranch.stored("../main", false))
    }
}
