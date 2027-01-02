package kr.kivilab.appbot

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AiMailboxRestartTest {
    @get:Rule val folder = TemporaryFolder()

    /** Two pairings; "b" has a subscribed session with one unread message from "a". Returns that session's address. */
    private fun filled(box: AiMailbox): String {
        box.seen("a", "Claude", "a"); box.seen("b", "Dot", "b")
        box.receive("b", "s1", "Dot")
        val to = box.peers().first { it.name.startsWith("Dot (") }.id
        assertEquals("queued", box.send("a", to, "hello", "k1").state)
        return to
    }

    @Test fun aQueuedMessageAndItsAddressSurviveARestart() {
        val old = AiMailbox { 5_000L }
        val to = filled(old)
        // the new process: its own clock starts again, and one minute passed on the wall clock
        val box = AiMailbox { 100L }
        assertTrue(box.restore(old.snapshot(1_000_000L), 1_060_000L))
        box.seen("a", "Claude", "a"); box.seen("b", "Dot", "b")
        assertTrue(box.peers().any { it.id == to })
        val note = box.receive("b", "s1", "Dot").single()
        assertEquals("hello", note.text); assertEquals("a", note.fromId)
        assertEquals("delivered", box.ack("b", note.id, "s1").state)
        assertEquals("delivered", box.status("a", note.id).state)
        assertEquals("a repeat of the same request is still the same message", note.id, box.send("a", to, "hello", "k1").id)
    }

    @Test fun anotherSessionStillCannotReadIt() {
        val old = AiMailbox { 0L }; filled(old)
        val box = AiMailbox { 0L }; box.restore(old.snapshot(0L), 0L)
        box.seen("a", "Claude", "a"); box.seen("b", "Dot", "b")
        assertTrue(box.receive("b", "s2", "Other").isEmpty()); assertTrue(box.receive("a", "s1", "Claude").isEmpty())
    }

    @Test fun theTimeTheAppWasOffCountsTowardTheRetention() {
        val old = AiMailbox { 0L }; filled(old)
        val box = AiMailbox { 0L }
        assertTrue(box.restore(old.snapshot(0L), AiMailbox.RETAIN_MS))
        box.seen("b", "Dot", "b")
        assertTrue(box.receive("b", "s1", "Dot").isEmpty())
    }

    @Test fun wakeTargetsAreKeptButLeasesAndDeviceNoticesAreNot() {
        val old = AiMailbox { 0L }
        old.seen("b", "Dot", "b")
        old.receive("b", "s1", "Dot", wake = WakeTarget("com.example.ai", "in", "send", "check"))
        old.notice("b", "s1", "lifecycle", "AppBot stopping")
        val text = old.snapshot(0L)
        assertFalse(text.contains("AppBot stopping"))
        val box = AiMailbox { 0L }; box.restore(text, 0L)
        assertTrue(box.listeningSeats().isEmpty())
        assertTrue(box.anyWakeTarget())
        // A stored target that no longer fits the format is dropped; the rest of the file still loads.
        val other = AiMailbox { 0L }
        assertTrue(other.restore(text.replace("com.example.ai", "not a package"), 0L))
        assertFalse(other.anyWakeTarget())
    }

    @Test fun aRevokedPairingLeavesNothingBehind() {
        val box = AiMailbox { 0L }; filled(box)
        box.revoke("b")
        val text = box.snapshot(0L)
        assertFalse(text.contains("hello")); assertFalse(text.contains("s1"))
    }

    @Test fun damagedTextChangesNothing() {
        val box = AiMailbox { 0L }; filled(box)
        for (bad in listOf("", "{", "{\"v\":2}", "{\"v\":1,\"wall\":0,\"seats\":[{}],\"notes\":[]}")) assertFalse(bad, box.restore(bad, 0L))
        assertEquals(1, box.receive("b", "s1", "Dot").size)
    }

    @Test fun theFileCarriesTheMailboxToTheNextProcess() {
        val file = folder.newFile("box.json").also { it.delete() }
        val old = AiMailbox { 0L }
        AiMailboxFile.attach(old, file) { 0L }
        filled(old)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!(file.isFile && file.readText().contains("hello")) && System.nanoTime() < deadline) Thread.sleep(20)
        val box = AiMailbox { 0L }
        AiMailboxFile.attach(box, file) { 0L }
        box.seen("b", "Dot", "b")
        assertEquals("hello", box.receive("b", "s1", "Dot").single().text)
    }

    @Test fun aSessionIsListedAgainOnItsFirstCallAfterARestart() {
        val core = AiNotificationCore(
            resolver = object : PairingResolver {
                override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? =
                    if (token == "good") task(AiPairing("pair-1", "Claude")) else null
            },
            ownPackage = { "own" }, sendGate = { null }, onWakeQueued = { _, _ -> }, mailbox = AiMailbox { 0L })
        core.registerSession("bad", null, "s0")
        assertTrue(core.mailbox.peers().isEmpty())
        core.registerSession("good", null, "s1")
        assertTrue(core.mailbox.peers().any { it.name.startsWith("Claude (") })
        val inbox: JSONArray? = core.inboxFor("good", null, "s1")
        assertNull(inbox)
    }
}
