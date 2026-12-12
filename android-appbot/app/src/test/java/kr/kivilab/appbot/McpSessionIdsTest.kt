package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class McpSessionIdsTest {
    private var now = 1_800_000_000_000L
    private fun ids() = McpSessionIds(clock = { now })

    @Test fun mintedIdsAre32HexAndOnlyValidForTheirOwner() {
        val s = ids(); val a = s.open("owner-a"); val b = s.open("owner-b")
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a)); assertNotEquals(a, b)
        assertTrue(s.check("owner-a", a)); assertFalse("another owner's id", s.check("owner-b", a)); assertTrue(s.check("owner-b", b))
    }

    @Test fun forgedAndMalformedIdsAreRefused() {
        val s = ids(); s.open("o")
        for (bad in listOf("ffffffffffffffffffffffffffffffff", "", "../../x", "ABCDEF0123456789ABCDEF0123456789", "0".repeat(31), "0".repeat(33), "legacy"))
            assertFalse("'$bad'", s.check("o", bad))
    }

    @Test fun anIdExpiresAfter24Hours() {
        val s = ids(); val id = s.open("o")
        now += McpSessionIds.TTL_MS - 1; assertTrue(s.check("o", id))
        now += 2; assertFalse(s.check("o", id))
    }

    @Test fun theOldestIdsBeyondThe32LiveCapAreDropped() {
        val s = ids(); val first = s.open("o")
        repeat(McpSessionIds.MAX_LIVE_PER_OWNER) { s.open("o") }
        assertFalse(s.check("o", first))
        assertTrue(s.check("o", s.open("o")))
    }

    @Test fun theNotFoundAnswersAreFixedJsonRpcErrors() {
        assertTrue(McpSessionIds.NOT_FOUND_BODY.contains("\"code\":-32001"))
        assertTrue(McpSessionIds.UNAVAILABLE_BODY.contains("\"code\":-32002"))
    }
}
