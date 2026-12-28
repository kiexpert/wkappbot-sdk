package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppChatTest {
    private var now = 0L
    private val ids = McpSessionIds({ now })
    private val tools = LocalAiTools(ids::isLocal, { "1234abcd" }, { now })
    private fun open(name: String) = ids.open("own", true).also { tools.register("own", it, name) }
    private fun call(h: String, name: String, args: JSONObject = JSONObject()) = tools.call("own", h, name, args)!!
    private fun peer(name: String) = tools.appPeers().first { it.name == name }

    @Test fun ownerTypedTextReachesTheSelectedSessionThroughTheSameMailbox() {
        val a = open("Claude"); val b = open("Codex")
        assertEquals(listOf("Claude", "Codex"), tools.appPeers().map { it.name })
        assertNull(tools.appSend(peer("Codex").id, "  안녕  "))
        val inbox = call(b, "ai_receive").getJSONArray("messages")
        assertEquals(1, inbox.length())
        assertEquals("안녕", inbox.getJSONObject(0).getString("text"))
        assertEquals(LocalAiTools.APP_ID, inbox.getJSONObject(0).getString("from"))
        assertEquals(0, call(a, "ai_receive").getJSONArray("messages").length())
        assertEquals("안녕", tools.appFeed().single().text)
        assertTrue(tools.appFeed().single().outgoing)
    }

    @Test fun aSessionAnswersTheOwnerAndTheReplyLandsUnderTheSentLine() {
        val a = open("Claude")
        var seen: Triple<String, String, String>? = null
        tools.onIncoming = { id, name, text -> seen = Triple(id, name, text) }
        tools.appSend(peer("Claude").id, "ping"); now++
        val listing = call(a, "ai_list")
        assertEquals(LocalAiTools.APP_ID, listing.getJSONObject("app").getString("recipientId"))
        val sent = call(a, "ai_send", JSONObject().put("route", "local").put("recipientId", LocalAiTools.APP_ID)
            .put("text", "pong").put("requestId", "r1"))
        assertEquals("delivered", sent.getString("state"))
        val feed = tools.appFeed()
        assertEquals(listOf("ping", "pong"), feed.map { it.text }) // oldest first: the newest bubble renders at the bottom
        assertEquals(listOf(true, false), feed.map { it.outgoing })
        assertEquals("pong", seen!!.third)
    }

    @Test fun badInputIsRefusedAndNothingIsQueued() {
        assertEquals("no_connected_ai", tools.appSend("x", "hi"))
        val a = open("Claude")
        assertEquals("unknown_recipient", tools.appSend("nobody", "hi"))
        assertEquals("invalid_text", tools.appSend(peer("Claude").id, "   "))
        assertEquals("invalid_text", tools.appSend(peer("Claude").id, "x".repeat(1001)))
        assertEquals(0, call(a, "ai_receive").getJSONArray("messages").length())
        assertTrue(tools.appFeed().isEmpty())
    }

    @Test fun feedIsBounded() {
        val a = open("Claude")
        repeat(250) { i ->
            call(a, "ai_send", JSONObject().put("route", "local").put("recipientId", LocalAiTools.APP_ID)
                .put("text", "m$i").put("requestId", "r$i"))
        }
        val feed = tools.appFeed()
        assertEquals(200, feed.size)
        assertEquals("m249", feed.last().text) // the newest stays, the oldest are dropped
        assertEquals("m50", feed.first().text)
    }

    @Test fun selectionMapsToTheRememberedTargetEvenAfterReconnect() {
        val claude = LocalAiTools.Peer("id1", "Claude"); val codex = LocalAiTools.Peer("id2", "Codex")
        assertEquals(codex, AppChat.target(codex, listOf(claude, codex)))
        assertNull(AppChat.target(null, listOf(claude, codex)))             // two connected, none chosen: the owner must tap one
        assertEquals(claude, AppChat.target(null, listOf(claude)))           // a single connected AI is the obvious target
        val reconnected = LocalAiTools.Peer("id9", "Codex")                  // same intelligence, new session id
        assertEquals(reconnected, AppChat.target(codex, listOf(claude, reconnected)))
        assertNull(AppChat.target(codex, listOf(claude, LocalAiTools.Peer("a", "Codex"), LocalAiTools.Peer("b", "Codex")))) // ambiguous name: do not guess
        assertNull(AppChat.target(codex, emptyList()))
    }
}
