package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A registered pairing can always be addressed; the caller sees which entry is itself; limits say what was wrong. */
class AiRegisteredRecipientsTest {
    private var now = 0L
    private val me = AiPairing(AiPairing.newId(), "Me")
    private val quiet = AiPairing(AiPairing.newId(), "Quiet")
    private var registered = listOf(me, quiet)
    private val box = AiMailbox { now }
    private val core = AiNotificationCore(
        resolver = object : PairingResolver {
            override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = task(me)
            override fun registered() = registered
        },
        ownPackage = { "kr.kivilab.appbot" }, sendGate = { null }, onWakeQueued = { _, _ -> }, mailbox = box,
    )
    private fun call(name: String, args: JSONObject = JSONObject()) = core.call("t", null, name, args)!!
    private fun rows() = call("ai_list").getJSONArray("recipients").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    private fun send(text: String = "hello", request: String = "r1") =
        call("ai_send", JSONObject().put("recipientId", quiet.id).put("text", text).put("requestId", request))

    @Test fun aQuietRegisteredPairingStaysListedAndTakesAMessage() {
        now += 60 * 60_000L
        val row = rows().single { it.getString("name") == "Quiet" }
        assertEquals(quiet.id, row.getString("recipientId"))
        assertFalse(row.getBoolean("canReceive"))
        assertEquals("queued", send().getString("state"))
    }

    @Test fun aRemovedPairingLeavesTheListAfterTheUsualWindow() {
        rows()
        registered = listOf(me)
        now += 60 * 60_000L
        assertEquals(listOf("Me"), rows().map { it.getString("name") })
    }

    @Test fun onlyTheCallersEntryIsSelf() =
        assertEquals(listOf("Me"), rows().filter { it.optBoolean("isSelf") }.map { it.getString("name") })

    @Test fun aBadRequestIdIsNamedAndAdvertised() {
        assertEquals("invalid_request_id", send(request = "a.b:c").getString("error"))
        val tools = core.addTools(org.json.JSONArray())
        val send = (0 until tools.length()).map { tools.getJSONObject(it) }.single { it.getString("name") == "ai_send" }
        assertEquals("^[A-Za-z0-9_-]{1,64}$",
            send.getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("requestId").getString("pattern"))
    }

    @Test fun textIsCountedInCharactersNotUtf16Units() {
        assertEquals("queued", send("😀".repeat(AiMailbox.MAX_TEXT)).optString("state"))
        assertFalse(send("😀".repeat(AiMailbox.MAX_TEXT + 1), "r2").getBoolean("ok"))
    }
}
