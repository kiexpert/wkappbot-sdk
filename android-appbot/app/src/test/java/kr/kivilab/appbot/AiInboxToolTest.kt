package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * ai_inbox: an explicit read-only inbox for an MCP client. It hands over the same pending messages that ride on the
 * caller's tool results (marked fetched, so ai_ack confirms them) without subscribing: no receive lease is opened or
 * renewed (canReceive does not change), no wake target is set and nothing is acknowledged. An optional timeoutMs
 * long-polls until the next message arrives, still without a lease.
 */
class AiInboxToolTest {
    private class Rig(realClock: Boolean = false) {
        val tokenA = "token-a-0123456789abcd"
        val tokenB = "token-b-0123456789abcd"
        val a = AiPairing("pair-a", "ChatGPT")
        val b = AiPairing("pair-b", "Quiet")
        var now = 0L
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(tokenA, "chatgpt"); it.addWithToken(tokenB, "quiet") }
        val dir = java.nio.file.Files.createTempDirectory("inbox").toFile()
        val sessions = McpSessionIds()
        val mailbox = if (realClock) AiMailbox() else AiMailbox { now }
        val notify = AiNotificationCore(
            resolver = object : PairingResolver {
                override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = when (token) {
                    tokenA -> task(a)
                    tokenB -> task(b)
                    else -> null
                }
                override fun registered() = listOf(a, b)
            },
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> }, mailbox = mailbox,
        )
        val backend = object : McpBackend {
            override val debuggable = true
            override fun gateBypassed() = true
            override fun serverVersion() = "t"
            override fun toolList() = JSONArray()
            override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
                McpGateStage.textResult("ran", false)
            override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
            override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
            override fun coreBudget(request: String): String? = null
            override fun filesDir() = dir
        }
        val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
            McpSessionRecorder(registry, { SessionLog(java.io.File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

        fun open(token: String) = sessions.open(SessionLog.ownerKey(token))
        fun dispatch(token: String, session: String, method: String, params: JSONObject) =
            dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString(),
                token, sessionHeader = session)!!
        fun init(token: String, session: String, client: String) =
            dispatch(token, session, "initialize", JSONObject().put("clientInfo", JSONObject().put("name", client)))
        fun tool(token: String, session: String, name: String, args: JSONObject = JSONObject()) =
            dispatch(token, session, "tools/call", JSONObject().put("name", name).put("arguments", args))
        fun body(reply: JSONObject) =
            JSONObject(reply.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text"))
        fun rows(reply: JSONObject) = body(reply).getJSONArray("recipients").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
        fun self(token: String, session: String) = rows(tool(token, session, "ai_list")).single { it.optBoolean("isSelf") }
        fun send(token: String, session: String, to: String, text: String, request: String) = body(tool(token, session, "ai_send",
            JSONObject().put("recipientId", to).put("text", text).put("requestId", request)))
        fun inbox(token: String, session: String, args: JSONObject = JSONObject()) = body(tool(token, session, "ai_inbox", args))
        fun messages(out: JSONObject) = out.getJSONArray("messages").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
    }

    @Test fun aiInboxIsAdvertisedAsAReadOnlyToolWithAnOptionalLongPoll() {
        val rig = Rig()
        assertTrue(rig.notify.owns("ai_inbox"))
        val arr = rig.notify.addTools(JSONArray())
        val spec = (0 until arr.length()).map { arr.getJSONObject(it) }.single { it.getString("name") == "ai_inbox" }
        assertTrue("read-only annotation", spec.getJSONObject("annotations").getBoolean("readOnlyHint"))
        val schema = spec.getJSONObject("inputSchema")
        assertEquals("no required argument", 0, schema.getJSONArray("required").length())
        val props = schema.getJSONObject("properties")
        assertEquals(AiMailbox.MAX_WAIT_MS.toInt(), props.getJSONObject("timeoutMs").getInt("maximum"))
        assertEquals(0, props.getJSONObject("timeoutMs").getInt("minimum"))
        assertTrue(props.has("name"))
        assertFalse("wake target arguments belong to ai_recv only", props.has("wakeApp"))
        assertTrue("read-only before the on-load lock, like ai_recv/ai_list", "ai_inbox" in McpActionGate.READ_ONLY_TOOLS)
    }

    @Test fun aiInboxHandsOverPendingMessagesWithoutOpeningALeaseAndAckStillConfirms() {
        val rig = Rig()
        val sA = rig.open(rig.tokenA); rig.init(rig.tokenA, sA, "chatgpt-web")
        val sB = rig.open(rig.tokenB); rig.init(rig.tokenB, sB, "quiet-client")
        val seatB = rig.self(rig.tokenB, sB).getString("recipientId")
        val sent = rig.send(rig.tokenA, sA, seatB, "hello inbox", "k-inbox")
        assertTrue(sent.getBoolean("ok"))
        assertEquals("queued", sent.getString("state"))
        assertFalse("nobody subscribed yet", rig.self(rig.tokenB, sB).getBoolean("canReceive"))
        val id = sent.getString("messageId")

        val first = rig.inbox(rig.tokenB, sB)
        assertTrue(first.getBoolean("ok"))
        val got = rig.messages(first)
        assertEquals(1, got.size)
        assertEquals("hello inbox", got[0].getString("text"))
        assertEquals(id, got[0].getString("messageId"))
        assertTrue("fromId lets the receiver answer", got[0].has("fromId"))
        assertFalse("reading the inbox opened no receive lease", rig.self(rig.tokenB, sB).getBoolean("canReceive"))

        // fetched is recorded for the sender, but nothing is acknowledged: still queued and still readable
        val st = rig.body(rig.tool(rig.tokenA, sA, "ai_status", JSONObject().put("messageId", id)))
        assertEquals("queued", st.getString("state"))
        assertTrue(st.getBoolean("fetched"))
        assertEquals("an unacknowledged message repeats on the next read", 1, rig.messages(rig.inbox(rig.tokenB, sB)).size)

        val ack = rig.body(rig.tool(rig.tokenB, sB, "ai_ack", JSONObject().put("messageId", id)))
        assertEquals("delivered", ack.getString("state"))
        assertEquals("an acknowledged message leaves the inbox", 0, rig.messages(rig.inbox(rig.tokenB, sB)).size)
        assertEquals("delivered", rig.body(rig.tool(rig.tokenA, sA, "ai_status", JSONObject().put("messageId", id))).getString("state"))
    }

    @Test fun aiInboxNeverRenewsOrOpensAReceiveLease() {
        val rig = Rig()
        val sB = rig.open(rig.tokenB); rig.init(rig.tokenB, sB, "quiet-client")
        rig.body(rig.tool(rig.tokenB, sB, "ai_recv", JSONObject().put("timeoutMs", 0)))
        assertTrue("ai_recv is the subscribing call", rig.self(rig.tokenB, sB).getBoolean("canReceive"))
        assertTrue(rig.inbox(rig.tokenB, sB).getBoolean("ok"))
        assertTrue("a read while the lease is live leaves it live", rig.self(rig.tokenB, sB).getBoolean("canReceive"))

        // let the 45 s lease run out; an inbox read must not renew it (nor open a new one)
        rig.now += AiMailbox.LEASE_MS + 1
        assertFalse("the lease ran out", rig.self(rig.tokenB, sB).getBoolean("canReceive"))
        assertTrue(rig.inbox(rig.tokenB, sB).getBoolean("ok"))
        assertFalse("ai_inbox renewed no lease", rig.self(rig.tokenB, sB).getBoolean("canReceive"))
    }

    @Test fun aiInboxLongPollWaitsForTheNextMessageWithoutALease() {
        val rig = Rig(realClock = true)
        val sA = rig.open(rig.tokenA); rig.init(rig.tokenA, sA, "chatgpt-web")
        val sB = rig.open(rig.tokenB); rig.init(rig.tokenB, sB, "quiet-client")
        val seatB = rig.self(rig.tokenB, sB).getString("recipientId")
        val sender = Thread {
            Thread.sleep(200)
            rig.notify.call(rig.tokenA, null, "ai_send",
                JSONObject().put("recipientId", seatB).put("text", "late arrival").put("requestId", "k-late"), null, null)
        }
        val started = System.nanoTime()
        sender.start()
        val out = rig.inbox(rig.tokenB, sB, JSONObject().put("timeoutMs", 5000))
        val elapsed = (System.nanoTime() - started) / 1_000_000
        sender.join()
        val got = rig.messages(out)
        assertEquals(1, got.size)
        assertEquals("late arrival", got[0].getString("text"))
        assertTrue("waited for the sender instead of returning at once ($elapsed ms)", elapsed >= 100)
        assertTrue("returned as the message arrived ($elapsed ms)", elapsed < 4500)
        assertFalse("the long poll opened no lease", rig.self(rig.tokenB, sB).getBoolean("canReceive"))

        // on a quiet seat (the message acknowledged) the wait simply ends, still without a lease
        assertEquals("delivered", rig.body(rig.tool(rig.tokenB, sB, "ai_ack", JSONObject().put("messageId", got[0].getString("messageId")))).getString("state"))
        val quiet = System.nanoTime()
        val empty = rig.inbox(rig.tokenB, sB, JSONObject().put("timeoutMs", 150))
        val waited = (System.nanoTime() - quiet) / 1_000_000
        assertEquals(0, rig.messages(empty).size)
        assertTrue("waited out the requested timeout ($waited ms)", waited >= 100)
        assertTrue("returned when the timeout ended ($waited ms)", waited < 3000)
        assertFalse("the timed wait opened no lease", rig.self(rig.tokenB, sB).getBoolean("canReceive"))
    }

    @Test fun aiInboxRejectsAnOutOfRangeWaitAndNeverTakesWakeArguments() {
        val rig = Rig()
        val sB = rig.open(rig.tokenB); rig.init(rig.tokenB, sB, "quiet-client")
        val tooLong = rig.body(rig.tool(rig.tokenB, sB, "ai_inbox", JSONObject().put("timeoutMs", AiMailbox.MAX_WAIT_MS + 1)))
        assertEquals("invalid_arguments", tooLong.getString("error"))
        val wake = rig.body(rig.tool(rig.tokenB, sB, "ai_inbox", JSONObject().put("wakeApp", "com.example.app")))
        assertEquals("invalid_arguments", wake.getString("error"))
        val wrongType = rig.body(rig.tool(rig.tokenB, sB, "ai_inbox", JSONObject().put("timeoutMs", "soon")))
        assertEquals("invalid_arguments", wrongType.getString("error"))
        assertFalse(rig.self(rig.tokenB, sB).getBoolean("canReceive"))
    }

    @Test fun aiInboxWorksForANamedCallerAndThroughTheCliVerb() {
        val rig = Rig()
        // a caller without a session header reads its own name seat, like ai_recv; ai_inbox itself creates no seat
        val ghost = rig.notify.call(rig.tokenB, null, "ai_inbox", JSONObject().put("name", "Ghost"), null, null)!!
        assertTrue(ghost.getBoolean("ok"))
        assertEquals(0, rig.messages(ghost).size)
        assertTrue("ai_inbox must not create a seat", rig.mailbox.peers().none { it.name.startsWith("Quiet · Ghost") })

        assertTrue(rig.notify.cli(rig.tokenB, null, listOf("ai", "recv", "0", "Duet"), null, null).getBoolean("ok"))
        rig.now += AiMailbox.LEASE_MS + 1
        val duet = rig.mailbox.peers().single { it.name.startsWith("Quiet · Duet") }
        assertFalse("the named seat's lease ran out", duet.listening)

        val sent = rig.notify.call(rig.tokenA, null, "ai_send",
            JSONObject().put("recipientId", duet.id).put("text", "for Duet").put("requestId", "k-duet"), null, null)!!
        assertTrue(sent.getBoolean("ok"))
        val cli = rig.notify.cli(rig.tokenB, null, listOf("ai", "inbox", "0", "Duet"), null, null)
        assertTrue(cli.getBoolean("ok"))
        assertEquals("for Duet", rig.messages(cli)[0].getString("text"))
        assertFalse("the CLI inbox read opened no lease", rig.mailbox.peers().single { it.id == duet.id }.listening)

        // a session seat through the wkappbot_cli `ai inbox` verb
        val sA = rig.open(rig.tokenA); rig.init(rig.tokenA, sA, "chatgpt-web")
        val sB = rig.open(rig.tokenB); rig.init(rig.tokenB, sB, "quiet-client")
        val seatB = rig.self(rig.tokenB, sB).getString("recipientId")
        assertTrue(rig.send(rig.tokenA, sA, seatB, "to the session seat", "k-cli").getBoolean("ok"))
        val out = rig.body(rig.tool(rig.tokenB, sB, "wkappbot_cli",
            JSONObject().put("args", JSONArray().put("ai").put("inbox"))))
        assertTrue(out.getBoolean("ok"))
        assertEquals("to the session seat", rig.messages(out)[0].getString("text"))
        assertFalse(rig.self(rig.tokenB, sB).getBoolean("canReceive"))
    }

    @Test fun aiInboxReadsThePairingSeatOfACallerWithoutSessionOrNameAndCliRefusesDashOptions() {
        val rig = Rig()
        // the pairing's own seat (no session header, no name): a peer sends to the pairing address
        val list = rig.notify.call(rig.tokenA, null, "ai_list", JSONObject(), null, null)!!
        val rows = list.getJSONArray("recipients").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
        val quiet = rows.single { it.getString("name") == "Quiet" }.getString("recipientId")
        val sent = rig.notify.call(rig.tokenA, null, "ai_send",
            JSONObject().put("recipientId", quiet).put("text", "to the pairing seat").put("requestId", "k-pair"), null, null)!!
        assertTrue(sent.getBoolean("ok"))
        val peek = rig.notify.call(rig.tokenB, null, "ai_inbox", JSONObject(), null, null)!!
        assertTrue(peek.getBoolean("ok"))
        assertEquals("to the pairing seat", rig.messages(peek)[0].getString("text"))
        assertFalse("reading the pairing seat opened no lease", rig.mailbox.peers().single { it.id == quiet }.listening)
        val id = rig.messages(peek)[0].getString("messageId")
        assertEquals("delivered", rig.notify.call(rig.tokenB, null, "ai_ack", JSONObject().put("messageId", id), null, null)!!.getString("state"))
        assertEquals(0, rig.messages(rig.notify.call(rig.tokenB, null, "ai_inbox", JSONObject(), null, null)!!).size)

        // the CLI inbox takes no option-shaped token as a seat name
        for (argv in listOf(listOf("ai", "inbox", "--wake-app"), listOf("ai", "inbox", "0", "--wake-app"))) {
            val out = rig.notify.cli(rig.tokenB, null, argv, null, null)
            assertFalse(out.getBoolean("ok"))
            assertEquals("invalid_arguments", out.getString("error"))
        }
    }

    @Test fun aiInboxLongPollEndsWhenTheSeatIsRevoked() {
        val box = AiMailbox()
        box.seen("cred", "Name")
        box.receive("cred", "sess", "Name · bot", 0)
        val revoker = Thread {
            Thread.sleep(150)
            box.revoke("cred")
        }
        val started = System.nanoTime()
        revoker.start()
        val out = box.inbox("cred", "sess", 5000, "sess")
        val elapsed = (System.nanoTime() - started) / 1_000_000
        revoker.join()
        assertTrue(out.isEmpty())
        assertTrue("the wait ended when the seat was revoked instead of running to the timeout ($elapsed ms)", elapsed < 3000)
    }
}
