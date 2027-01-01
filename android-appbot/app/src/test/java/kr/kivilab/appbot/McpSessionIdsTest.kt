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
        repeat(McpSessionIds.MAX_LIVE_PER_CLIENT) { s.open("o") }
        assertFalse(s.check("o", first))
        assertTrue(s.check("o", s.open("o")))
    }

    private class Disk(var text: String? = null) : McpSessionIds.Store {
        override fun load() = text
        override fun save(text: String) { this.text = text }
    }
    private fun started(disk: McpSessionIds.Store) = McpSessionIds(clock = { now }, store = disk)

    @Test fun anIdOutlivesAnAppRestartForItsOwnerOnly() {
        val disk = Disk(); val id = started(disk).open("owner-a")
        val next = started(disk)
        assertTrue(next.check("owner-a", id)); assertNull(next.rejection("owner-a", id))
        assertFalse(next.check("owner-b", id)); assertEquals("session_other_owner", next.rejection("owner-b", id))
        now += McpSessionIds.TTL_MS + 1
        assertFalse(next.check("owner-a", id)); assertFalse("a restart does not extend it", started(disk).check("owner-a", id))
    }

    @Test fun theStorageHoldsNoIdAndNoDirectLocalOne() {
        val disk = Disk(); val s = started(disk); val id = s.open("o"); val local = s.open("o", local = true); s.open("o")
        assertFalse(disk.text!!.contains(id)); assertTrue(s.isLocal("o", local))
        val next = started(disk)
        assertTrue(next.check("o", id)); assertFalse(next.check("o", local)); assertFalse(next.isLocal("o", id))
    }

    @Test fun theCapHoldsAcrossARestart() {
        val disk = Disk(); val first = started(disk).open("o")
        repeat(McpSessionIds.MAX_LIVE_PER_CLIENT - 1) { started(disk).open("o") }
        assertTrue(started(disk).check("o", first))
        started(disk).open("o")
        assertFalse(started(disk).check("o", first))
    }

    @Test fun damagedOrFailingStorageOnlyForgets() {
        val disk = Disk(); val id = started(disk).open("o")
        disk.text = "junk\n\n" + "f".repeat(64) + " never o\n" + "e".repeat(64) + " ${now + 10 * McpSessionIds.TTL_MS} o\n" + disk.text
        assertTrue(started(disk).check("o", id))
        val broken = started(object : McpSessionIds.Store {
            override fun load(): String? = throw IllegalStateException()
            override fun save(text: String) = throw IllegalStateException()
        })
        assertTrue(broken.check("o", broken.open("o")))
    }

    @Test fun theNotFoundAnswersAreFixedJsonRpcErrors() {
        assertTrue(McpSessionIds.NOT_FOUND_BODY.contains("\"code\":-32001"))
        assertTrue(McpSessionIds.UNAVAILABLE_BODY.contains("\"code\":-32002"))
    }

    @Test fun theOwnersTotalHoldsAndTheClientHoldingTheMostGivesUpTheOneUsedLeast() {
        val s = ids(); fun open(client: String) = s.open("o").also { s.bindClient(it, client) }
        val quiet = open("quiet"); val first = open("app0"); val second = open("app0")
        assertTrue(s.check("o", first))
        for (app in 0..3) repeat(if (app == 0) McpSessionIds.MAX_LIVE_PER_CLIENT - 2 else McpSessionIds.MAX_LIVE_PER_CLIENT) { open("app$app") }
        assertTrue(s.check("o", quiet)); assertTrue(s.check("o", first)); assertFalse(s.check("o", second))
    }
}
