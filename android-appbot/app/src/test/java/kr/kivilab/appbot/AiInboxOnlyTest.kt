package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An inbox-only pairing (an OAuth grant) receives and acknowledges; every other mailbox action is refused. */
class AiInboxOnlyTest {
    private val inbox = AiPairing(AiPairing.newId(), "oauth", inboxOnly = true)
    private val named = AiPairing(AiPairing.newId(), "named")
    private var sends = 0
    private val core = AiNotificationCore(
        resolver = object : PairingResolver {
            override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? =
                when (token) { "inbox" -> task(inbox); "named" -> task(named); else -> null }
        },
        ownPackage = { "kr.kivilab.appbot" },
        sendGate = { sends++; null },
        onWakeQueued = { _, _ -> },
    )
    private fun call(token: String, name: String, args: JSONObject = JSONObject()) = core.call(token, null, name, args, "s-$token")!!
    private fun poll() = JSONObject().put("timeoutMs", 0)

    @Test fun sendListStatusAndWakeAreRefused() {
        assertTrue(call("inbox", "ai_recv", poll()).getBoolean("ok"))
        assertEquals("inbox_receive_only", call("inbox", "ai_list").getString("error"))
        assertEquals("inbox_receive_only", call("inbox", "ai_status", JSONObject().put("messageId", "m")).getString("error"))
        val send = JSONObject().put("recipientId", named.id).put("text", "x").put("requestId", "r1")
        assertEquals("inbox_receive_only", call("inbox", "ai_send", send).getString("error"))
        val wake = poll().put("wakeApp", "org.example.a").put("wakeInput", "i").put("wakeSend", "s").put("wakeText", "t")
        assertEquals("wake_not_authorized", call("inbox", "ai_recv", wake).getString("error"))
        assertEquals(0, sends)
    }

    @Test fun anAddressedMessageIsReceivedAndAcknowledged() {
        call("inbox", "ai_recv", poll())
        call("named", "ai_recv", poll())
        val to = core.mailbox.peers().first { it.name.startsWith("oauth") }.id
        val sent = call("named", "ai_send", JSONObject().put("recipientId", to).put("text", "hi").put("requestId", "r2"))
        assertTrue(sent.getBoolean("ok"))
        val got = call("inbox", "ai_recv", poll()).getJSONArray("messages")
        assertEquals("hi", got.getJSONObject(0).getString("text"))
        assertEquals("delivered", call("inbox", "ai_ack", JSONObject().put("messageId", sent.getString("messageId"))).getString("state"))
    }
}
