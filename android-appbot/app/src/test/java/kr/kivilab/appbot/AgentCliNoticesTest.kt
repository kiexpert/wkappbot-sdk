package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentCliNoticesTest {
    private val line = "AGENT-CLI codex needs-login https://example.test/device?c=12345678 code ABCD-1234"

    @Test fun aNeedsLoginLineNamesTheModelOnceAndOnlyAtALineStart() {
        // a repeated line names its model once; an indented line still starts a line
        assertEquals(listOf(AgentCliNotices.Login("codex"), AgentCliNotices.Login("gemini")),
            AgentCliNotices.scan("noise\n$line\n$line\n  AGENT-CLI gemini needs-login"))
        assertTrue(AgentCliNotices.scan("the AGENT-CLI codex needs-login word in a sentence").isEmpty())
    }

    @Test fun theAgentCmdContractLineNamesTheModelFromItsRunCommand() {
        val real = "AGENT-CLI status=needs-login run='codex login --device-auth' url=https://example.test/device?c=87654321 code=WXYZ-2345"
        assertEquals(listOf(AgentCliNotices.Login("codex")), AgentCliNotices.scan("exit 3\n$real"))
        assertEquals(listOf(AgentCliNotices.Login("gemini")), AgentCliNotices.scan("AGENT-CLI status=needs-login run=\"/usr/bin/gemini auth\""))
        assertEquals(listOf(AgentCliNotices.Login("agent-cli")), AgentCliNotices.scan("AGENT-CLI status=needs-login"))
        val red = AgentCliNotices.redact(real)
        assertTrue("run='codex login --device-auth'" in red); assertFalse("WXYZ-2345" in red); assertFalse("example.test" in red); assertFalse("87654321" in red)
    }

    @Test fun theNoticeNamesTheRoadAndNeverTheCodeOrTheAddress() {
        val n = AgentCliNotices.noticeText(AgentCliNotices.Login("codex"))
        assertTrue("code_wait" in n); assertFalse("ABCD" in n); assertFalse("example.test" in n)
    }

    @Test fun redactMasksTheAddressAndTheCodeOnTheLineOnly() {
        val out = AgentCliNotices.redact("before 11112222\n$line\nafter ZZZZ-9999")
        assertFalse("ABCD-1234" in out); assertFalse("example.test" in out); assertFalse("12345678" in out)
        assertTrue("[login-url]" in out); assertTrue("before 11112222" in out); assertTrue("ZZZZ-9999" in out)
    }

    @Test fun redactResultCopiesAndLeavesOtherResultsAlone() {
        val r = McpGateStage.textResult(line, false)
        val red = AgentCliNotices.redactResult(r)
        assertNotSame(r, red); assertTrue("ABCD-1234" in AgentCliNotices.textOf(r)); assertFalse("ABCD-1234" in AgentCliNotices.textOf(red))
        val plain = McpGateStage.textResult("{\"ok\":true}", false)
        assertSame(plain, AgentCliNotices.redactResult(plain))
    }

    @Test fun aMailboxNoticeForASessionIsAlsoReadableThroughReceiveAndAck() {
        val box = AiMailbox()
        box.seen("p1", "pair", "p1")
        box.register("p1", "S", "client")
        box.notice("p1", "S", "task_done", "task t1 done")
        // the seat key of ai_recv is another id of the same session: without alsoSession the notice is invisible, with it the notice is read and acked
        assertTrue(box.receive("p1", "local-S", null, 0, null, null).isEmpty())
        val notes = box.receive("p1", "local-S", null, 0, null, "S")
        assertEquals(listOf("task_done"), notes.map { it.kind })
        assertEquals("delivered", box.ack("p1", notes[0].id, "local-S", "S").state)
        assertTrue(box.receive("p1", "local-S", null, 0, null, "S").isEmpty())
    }
}
