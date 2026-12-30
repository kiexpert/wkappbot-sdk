package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

class NoticeFollowTest {
    private var now = 0L
    private val gate = NotificationEventGate({ now })
    private val store = NoticeStore.Memory()
    private val woken = ArrayList<Pair<String, WakeTarget>>()
    private val debounce = WakeDebounce({ now })
    private val resolver = object : PairingResolver {
        override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = task(AiPairing("pair-1", "phone AI"))
        override fun registered() = listOf(AiPairing("pair-1", "phone AI"))
    }
    private fun core() = AiNotificationCore(resolver = resolver, ownPackage = { "kr.kivilab.appbot" }, sendGate = { null },
        onWakeQueued = { _, _ -> }, events = gate, store = store,
        onNoticeWake = { id, w -> if (debounce.tryAcquire(id)) woken.add(id to w) })
    private val chat = "com.kakao.talk"
    private fun texts(core: AiNotificationCore, session: String = "s1", waitMs: Long = 0) =
        core.mailbox.receive("pair-1", session, waitMs = waitMs, alsoSession = session).map { it.text }

    @Test fun nothingBeforeOnLoadThenFactsOnlyWithinASecond() {
        val core = core()
        core.follow
        assertTrue(gate.record(chat).isEmpty())
        val line = core.follow.follow("t", null, "s1", "claude-ai", setOf(chat))!!
        assertTrue(line, "1 app(s)" in line && "com.anthropic.claude" in line)
        assertNull(core.follow.follow("t", null, "s1", "claude-ai", setOf(chat)))
        var got = emptyList<String>()
        val waiting = thread { got = texts(core, waitMs = 10_000) }
        Thread.sleep(100)
        val started = System.nanoTime()
        gate.record(chat)
        waiting.join(5_000)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
        val o = org.json.JSONObject(got.single())
        assertEquals(setOf("event", "package", "ruleId", "seq", "ts"), o.keys().asSequence().toSet())
        assertTrue(gate.record("com.other.app").isEmpty())
    }

    @Test fun nothingAfterTheSessionEndsAndNothingWithoutAPickedApp() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", emptySet())
        assertTrue(gate.record(chat).isEmpty())
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat))
        assertEquals(1, gate.record(chat).size)
        now += McpSessionIds.TTL_MS + 1
        assertTrue(gate.record(chat).isEmpty())
    }

    @Test fun aKnownClientIsWokenOnceForTenEventsAndAnUnknownOneNever() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat))
        repeat(10) { gate.record(chat) }
        assertEquals(1, woken.size)
        assertEquals("com.anthropic.claude", woken[0].second.app)
        assertEquals(ChatWake.PHRASE, woken[0].second.text)
        assertEquals(10, core.mailbox.waitingEvents("pair-1", "s1"))
        assertTrue("events never ride on another result", core.mailbox.collect("pair-1", "s1").isEmpty())
        woken.clear()
        val other = core.follow.follow("t", null, "s2", "claude-code", setOf(chat))!!
        assertTrue(other, "No wake" in other)
        now += WakeDebounce.INTERVAL_MS + 1
        gate.record(chat)
        assertEquals(1, woken.size)
        for (name in listOf(null, "claude", "claude-ai chatgpt", "my-claude-ai")) assertNull(name, ChatWake.forClient(name))
    }

    @Test fun theWakeComesBackAfterARestartByTheNextCall() {
        core().follow.follow("t", null, "s1", "claude-ai", setOf(chat))
        val restarted = core()
        restarted.follow.follow("t", null, "s1", null, setOf(chat))
        gate.record(chat)
        assertEquals("com.anthropic.claude", woken.single().second.app)
    }

    @Test fun aNoticeDuringAToolCallCannotStopEitherThread() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat))
        val one = thread(isDaemon = true) { repeat(3_000) { gate.record(chat) } }
        val two = thread(isDaemon = true) {
            repeat(3_000) { core.follow.follow("t", null, "s1", "claude-ai", if (it % 2 == 0) setOf(chat) else setOf(chat, "com.other.app")) }
        }
        one.join(20_000); two.join(20_000)
        assertFalse("a thread is stuck", one.isAlive || two.isAlive)
    }

    @Test fun theChatAppsOwnNotificationIsListedButDoesNotWakeIt() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf("com.anthropic.claude"))
        gate.record("com.anthropic.claude")
        assertEquals(1, core.mailbox.waitingEvents("pair-1", "s1"))
        assertTrue(woken.isEmpty())
    }

    @Test fun aWakeRefusedInsideTheMinuteRunsAtItsEndOnlyIfStillWanted() {
        val later = ArrayList<Pair<Long, () -> Unit>>()
        val wake = TrailingWake(WakeDebounce({ now })) { ms, task -> later.add(ms to task) }
        var runs = 0
        var wanted = true
        wake.offer("a", { wanted }) { runs++ }
        now += 30_000
        wake.offer("a", { wanted }) { runs++ }
        wake.offer("a", { wanted }) { runs++ }
        assertEquals(1, runs)
        assertEquals(listOf(30_000L), later.map { it.first })
        now += 30_000
        later.removeAt(0).second()
        assertEquals(2, runs)
        now += 1
        wake.offer("a", { wanted }) { runs++ }
        wanted = false
        now += WakeDebounce.INTERVAL_MS
        later.removeAt(0).second()
        assertEquals(2, runs)
    }

    @Test fun onlyACompleteOnLoadReadCounts() {
        val g = McpActionGate()
        assertFalse(g.onloadRead("s"))
        g.recordRead("s", "wkedit", null, null)
        assertFalse(g.onloadRead("s"))
        g.recordRead("s", "on-load", null, null)
        assertTrue(g.onloadRead("s"))
        g.listRequired = true
        assertFalse("a required list not yet received does not count", g.onloadRead("s"))
    }

    @Test fun readingOnLoadThroughTheDispatcherSubscribesAndNothingElseDoes() {
        val token = "test-token-0123456789"
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(token, "tester") }
        val dir = java.nio.file.Files.createTempDirectory("follow").toFile()
        val sessions = McpSessionIds()
        val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> }, events = gate, store = store)
        val backend = object : McpBackend {
            override val debuggable = true
            override fun gateBypassed() = true
            override fun serverVersion() = "t"
            override fun toolList() = org.json.JSONArray()
            override fun noticeApps() = setOf(chat)
            override fun callTool(name: String, args: org.json.JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
                McpGateStage.textResult("ran", false)
            override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
            override fun codeWait(owner: String, service: String, timeoutMs: Long) = org.json.JSONObject()
            override fun coreBudget(request: String): String? = null
            override fun filesDir() = dir
        }
        val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
            McpSessionRecorder(registry, { SessionLog(java.io.File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)
        val session = sessions.open(SessionLog.ownerKey(token))
        fun send(method: String, params: org.json.JSONObject) = dispatcher.dispatch(org.json.JSONObject().put("jsonrpc", "2.0").put("id", 1)
            .put("method", method).put("params", params).toString(), token, sessionHeader = session).toString()
        fun cli(vararg words: String) = send("tools/call", org.json.JSONObject().put("name", "wkappbot_cli")
            .put("arguments", org.json.JSONObject().put("args", org.json.JSONArray(words.toList()))))
        send("initialize", org.json.JSONObject().put("clientInfo", org.json.JSONObject().put("name", "claude-ai")))
        assertFalse("follows phone notices" in cli("a11y", "tree"))
        assertTrue("nothing before on-load", gate.record(chat).isEmpty())
        assertTrue("follows phone notices" in cli("skill", "read", "on-load"))
        assertEquals(1, gate.record(chat).size)
        val other = cli("a11y", "tree")
        assertTrue(other, "1 notices waiting: ai_recv" in other)
        assertFalse(other, "notification_arrived" in other)
        val got = send("tools/call", org.json.JSONObject().put("name", "ai_recv").put("arguments", org.json.JSONObject().put("timeoutMs", 0)))
        assertTrue(got, "notification_arrived" in got && chat in got)
    }
}
