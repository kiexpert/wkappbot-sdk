package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalAiToolsTest {
    private var now = 0L
    private val ids = McpSessionIds({ now })
    private val tools = LocalAiTools(ids::isLocal, { "1234abcd" }, { now })
    private fun open(name: String, owner: String = "own", local: Boolean = true) =
        ids.open(owner, local).also { tools.register(owner, it, name) }
    private fun call(header: String?, name: String, args: JSONObject = JSONObject(), owner: String = "own") =
        tools.call(owner, header, name, args)!!
    private fun self(h: String, owner: String = "own") = call(h, "ai_list", owner = owner)
        .getJSONObject("self").getString("recipientId")
    private fun send(h: String, to: String, req: String = "request", route: String = "local") =
        call(h, "ai_send", JSONObject().put("route", route).put("recipientId", to)
            .put("text", "테스트").put("requestId", req))
    private fun mid(id: String) = JSONObject().put("messageId", id)

    @Test fun onlyAnExactTargetCanReadAndAck() {
        val a = open("A"); val b = open("B"); val c = open("C")
        val other = open("Other", "other")
        val listing = call(a, "ai_list")
        assertEquals(2, listing.getJSONArray("recipients").length())
        assertEquals("1234abcd", listing.getJSONObject("self").getString("machineIdHint"))
        assertFalse(listing.toString().contains(b))
        assertEquals("unknown_recipient", send(a, self(other, "other")).getString("error"))
        val queued = send(a, self(b))
        assertEquals("queued", queued.getString("state"))
        val messageId = queued.getString("messageId")
        assertEquals("not_found", call(b, "ai_ack", mid(messageId)).getString("error"))
        assertEquals(0, call(c, "ai_receive").getJSONArray("messages").length())
        val note = call(b, "ai_receive").getJSONArray("messages").getJSONObject(0)
        assertEquals("data", note.getString("trust"))
        assertEquals(self(a), note.getString("from"))
        assertEquals("not_found", call(c, "ai_ack", mid(messageId)).getString("error"))
        assertEquals("delivered", call(b, "ai_ack", mid(messageId)).getString("state"))
        assertEquals("delivered", call(a, "ai_status", mid(messageId)).getString("state"))
    }

    @Test fun selfSendIsExplicitAndIdempotent() {
        val a = open("A"); val b = open("B")
        val first = send(a, self(a))
        assertEquals(first.getString("messageId"), send(a, self(a)).getString("messageId"))
        assertEquals("request_id_reused", send(a, self(b)).getString("error"))
        assertEquals("unsupported_route", send(a, self(a), route = "auto").getString("error"))
        assertEquals(1, call(a, "ai_receive").getJSONArray("messages").length())
    }

    @Test fun publicAndRemoteIdentifiersCannotActAsLocalSessions() {
        val a = open("A"); val b = open("B"); val remote = open("Remote", local = false)
        val address = self(b); val msg = send(a, address).getString("messageId")
        for (h in listOf(remote, address, null)) assertEquals("local_session_required", call(h, "ai_receive").getString("error"))
        assertEquals("invalid_arguments", call(a, "ai_ack", mid(msg).put("recipientId", address)).getString("error"))
        now = 599999
        call(a, "ai_list")
        now++
        val replacement = open("B")
        assertNotEquals(address, self(replacement))
        assertEquals("unknown_recipient", send(a, address, "replacement").getString("error"))
        assertEquals(0, call(replacement, "ai_receive").getJSONArray("messages").length())
        assertTrue(LocalAiTools.journalId(b).matches(Regex("local-[a-f0-9]{32}")))
        assertFalse(LocalAiTools.journalId(b).contains(b))
    }

    @Test fun systemBrowserReturnUsesOnlyTheOpeningLocalSession() {
        val a = open("A"); val b = open("B")
        tools.controlReturned("wrong", a, 2)
        assertEquals(0, call(a, "ai_receive").getJSONArray("messages").length())
        tools.controlReturned("own", a, 2)
        assertEquals(0, call(b, "ai_receive").getJSONArray("messages").length())
        val note = call(a, "ai_receive").getJSONArray("messages").getJSONObject(0)
        assertEquals("browser_control_returned", note.getString("event"))
        assertEquals(2, note.getInt("tabSlot"))
        assertFalse(call(b, "ai_ack", mid(note.getString("messageId"))).getBoolean("ok"))
        assertTrue(call(a, "ai_ack", mid(note.getString("messageId"))).getBoolean("ok"))
    }

    @Test fun completionUsesOnlyTheVerifiedLocalReceiveRouteAndOrigin() {
        val a = open("A"); val sibling = open("B"); val remote = open("Remote", local = false)
        val other = open("Other", "other")
        tools.notice("wrong-owner", a, "task_done", "must not queue")
        tools.notice("own", remote, "task_done", "must not queue")
        assertEquals(0, call(a, "ai_receive").getJSONArray("messages").length())
        tools.notice("own", a, "task_done", "task fixture-one (a11y_wait) done")
        assertNull(tools.call("own", a, "ai_recv", JSONObject().put("timeoutMs", 0)))
        val received = call(a, "ai_receive").getJSONArray("messages")
        assertEquals(1, received.length())
        val note = received.getJSONObject(0)
        assertEquals("task_done", note.getString("kind"))
        assertEquals("AppBot", note.getString("from"))
        assertEquals("data", note.getString("trust"))
        assertEquals("task fixture-one (a11y_wait) done", note.getString("text"))
        assertEquals(0, call(sibling, "ai_receive").getJSONArray("messages").length())
        assertEquals(0, call(other, "ai_receive", owner = "other").getJSONArray("messages").length())
        assertEquals("not_found", call(sibling, "ai_ack", mid(note.getString("messageId"))).getString("error"))
        assertEquals("delivered", call(a, "ai_ack", mid(note.getString("messageId"))).getString("state"))
        assertEquals(0, call(a, "ai_receive").getJSONArray("messages").length())
    }
}
