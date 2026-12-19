package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AgentDispatchTest {
    private val brief = "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo the thing."

    @Test fun execAgentCmdAndTheAgentVerbAreRecognised() {
        assertTrue(AgentDispatch.matches(listOf("exec", "Agent.cmd", "--model", "codex")))
        assertTrue(AgentDispatch.matches(listOf("exec", "bin/agent.cmd")))
        assertTrue(AgentDispatch.matches(listOf("agent", "--model", "x")))
        assertFalse(AgentDispatch.matches(listOf("exec", "com.android.settings"))); assertFalse(AgentDispatch.matches(listOf("a11y", "tree")))
    }

    @Test fun parseReadsModelAndFileOrInlineBriefAndRejectsTheRest() {
        val ok = AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "codex", "--file", "briefs/b.txt")) { if (it == "briefs/b.txt") brief else null }
        assertEquals("codex", (ok as AgentDispatch.Parsed.Ok).request.model); assertEquals(brief, ok.request.brief)
        assertTrue(AgentDispatch.parse(listOf("agent", "--brief", brief)) { null } is AgentDispatch.Parsed.Error) // no model
        assertEquals("brief_not_found", (AgentDispatch.parse(listOf("agent", "--model", "m", "--file", "x")) { null } as AgentDispatch.Parsed.Error).code)
        assertEquals("invalid_arguments", (AgentDispatch.parse(listOf("agent", "--model", "m", "--rm")) { null } as AgentDispatch.Parsed.Error).code)
    }

    @Test fun aBriefWithoutThreeSkillReadsIsRefusedAndOneWithThemPasses() {
        assertNull(AgentDispatch.guard(brief))
        assertNotNull(AgentDispatch.guard("wkappbot skill read a\nwkappbot skill read b\nDo it."))
        assertNotNull(AgentDispatch.guard("just do it"))
    }

    @Test fun theModelPicksAPairedPeerByNameNeverTheCallerItself() {
        val peers = listOf(AiMailbox.Peer("1", "Claude (ab12)", true), AiMailbox.Peer("2", "Codex (cd34)", true))
        assertEquals("2", AgentDispatch.pick(peers, "codex", "1")!!.id)
        assertNull(AgentDispatch.pick(peers, "claude", "1")); assertNull(AgentDispatch.pick(peers, "gemini", null))
    }

    @Test fun dispatchedBriefReachesThePairedAiThroughTheMailboxAsASectorTask() {
        val box = AiMailbox { 0L }
        box.seen("caller", "Dot"); box.seen("worker", "Codex")
        box.receive("worker", "session-worker", "Codex")
        val to = box.dispatchPeers("caller").single().id
        val sent = box.send("caller", to, "[sector_task s1] $brief", "sector-s1", null, kind = "sector_task")
        assertTrue(sent.ok)
        val got = box.receive("worker", "session-worker").single()
        assertEquals("sector_task", got.kind); assertTrue(got.text.startsWith("[sector_task s1]"))
    }

    @Test fun fileReaderStaysInsideTheFilesFolder() {
        val dir = java.nio.file.Files.createTempDirectory("agent").toFile()
        java.io.File(dir, "b.txt").writeText("hi")
        val read = AgentDispatch.fileReader(dir)
        assertEquals("hi", read("b.txt")); assertNull(read("../etc/passwd")); assertNull(read("missing.txt"))
    }

    @Test fun aNoticeForTheStartingSessionArrivesWithItsKind() {
        val box = AiMailbox { 0L }
        box.seen("cred", "Dot"); box.register("cred", "s1", "Dot")
        box.notice("cred", "s1", "task_done", "task t1 (a11y_history) done")
        val n = box.collect("cred", "s1").single()
        assertEquals("task_done", n.kind); assertEquals("AppBot", n.from)
        assertTrue(box.collect("cred", "other").isEmpty())
    }

    @Test fun sectorRoutingExcludesInboxOnlySelfAndAmbiguousPeers() {
        val box = AiMailbox { 0L }
        box.seen("send", "Sender")
        box.seen("read", "Inbox-only", sectorEligible = false)
        box.seen("one", "Worker A")
        box.seen("two", "Worker B")
        box.receive("send", "session-self", "Codex")
        box.receive("read", "session-inbox", "Inbox only")
        val noSector = box.peers().single { it.name.startsWith("Inbox only (") }
        assertEquals("unknown_recipient", box.send("send", noSector.id, "synthetic brief", "sq0", kind = "sector_task").state)
        box.receive("one", "session-one", "Codex one")
        val yes = AgentDispatch.pick(box.dispatchPeers("send"), "codex", null)!!
        assertEquals("unknown_recipient", box.send("read", yes.id, "synthetic brief", "sq1", kind = "sector_task").state)
        box.receive("two", "session-two", "Codex two")
        assertNull(AgentDispatch.pick(box.dispatchPeers("send"), "codex", null))
        assertNotNull(AgentDispatch.pick(box.dispatchPeers("send"), "codex one", null))
        assertTrue(box.receive("read", "session-inbox").isEmpty())
    }

    @Test fun completionForUnknownOrDifferentSeatNeverFallsBackToPairing() {
        val box = AiMailbox { 0L }
        box.seen("paired", "Owner"); box.seen("other", "Other")
        box.register("paired", "s1", "A"); box.register("paired", "s2", "B")
        assertEquals("unknown_recipient", box.notice("paired", "absent", "task_done", "not queued").state)
        val note = box.notice("paired", "s1", "task_done", "bounded status")
        assertTrue(box.receive("paired", "s2").isEmpty())
        assertTrue(box.receive("paired").isEmpty())
        assertTrue(box.receive("other", "s1").isEmpty())
        val id = requireNotNull(note.id)
        assertEquals("not_found", box.ack("paired", id, "s2").state)
        assertEquals("bounded status", box.receive("paired", "s1").single().text)
        assertEquals("delivered", box.ack("paired", id, "s1").state)
    }
}
