package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

class NoticeFollowTest {
    private var now = 0L
    private var looked = 0
    private var lookedAt = 0L
    private val gate = NotificationEventGate({ now })
    private val store = NoticeStore.Memory()
    private val woken = ArrayList<NoticeTarget>()
    private val messageWoken = ArrayList<NoticeTarget>()
    private var front: ChatSnap? = claude()
    private fun claude(title: String = "Trip plan", app: String = "com.anthropic.claude") = ChatSnap(app, 2316, listOf(
        ChatNode(0, "android.widget.TextView", text = title, left = 100, top = 80, right = 600, bottom = 140),
        ChatNode(1, "android.widget.EditText", left = 77, top = 1154, right = 828, bottom = 1280, editable = true, focused = true),
        ChatNode(2, "android.widget.Button", desc = "응답 중지", left = 726, top = 1275, right = 852, bottom = 1401, clickable = true)))
    private val resolver = object : PairingResolver {
        override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = task(AiPairing("pair-1", "phone AI"))
        override fun registered() = listOf(AiPairing("pair-1", "phone AI"))
    }
    private fun core() = AiNotificationCore(resolver = resolver, ownPackage = { "kr.kivilab.appbot" }, sendGate = { null },
        onWakeQueued = { _, _ -> }, events = gate, store = store, screen = { looked++; front },
        onNoticeWake = { woken.add(it) }, clock = { now }, onMessageWake = { messageWoken.add(it) })
    private val chat = "com.kakao.talk"
    private fun texts(core: AiNotificationCore, session: String = "s1", waitMs: Long = 0) =
        core.mailbox.receive("pair-1", LocalAiTools.journalId(session), waitMs = waitMs, alsoSession = session).map { it.text }

    @Test fun nothingBeforeOnLoadThenFactsOnlyWithinASecond() {
        val core = core()
        core.follow
        assertTrue(gate.record(chat).isEmpty())
        val line = core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)!!
        assertTrue(line, "1 app(s)" in line && "Wake target: registered" in line && "Trip plan" !in line)
        assertNull(core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), false))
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
        core.follow.follow("t", null, "s1", "claude-ai", emptySet(), true)
        assertTrue(gate.record(chat).isEmpty())
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        assertEquals(1, gate.record(chat).size)
        now += McpSessionIds.TTL_MS + 1
        assertTrue(gate.record(chat).isEmpty())
    }

    @Test fun onlyAChatClientWhoseOwnAppIsInFrontIsRegistered() {
        val core = core()
        for ((client, app) in listOf("claude-code" to "com.anthropic.claude", "claude-ai" to "com.kakao.talk",
            "claude-ai" to "com.android.chrome", "claude-ai" to "com.example.bank", "claude-ai" to "com.openai.chatgpt", "openai-mcp" to "com.anthropic.claude")) {
            front = claude(app = app)
            val line = core.follow.follow("t", null, "s-$client-$app", client, setOf(chat), true)!!
            assertTrue("$client $app $line", "No wake target" in line)
        }
        gate.record(chat)
        assertTrue(woken.isEmpty())
        front = claude(app = "kr.kivilab.appbot")
        core.follow.follow("t", null, "later", "claude-ai", setOf(chat), true)
        front = claude()
        assertTrue("Wake target: registered" in core.follow.follow("t", null, "later", "claude-ai", setOf(chat), true)!!)
    }

    @Test fun onlyTheNewestLiveSessionOfAChatAppIsWoken() {
        val core = core()
        core.follow.follow("t", null, "old", "claude-ai", setOf(chat), true)
        now += 1_000
        front = claude("Other talk")
        core.follow.follow("t", null, "new", "claude-ai", setOf(chat), true)
        gate.record(chat)
        assertEquals(listOf("new"), woken.map { it.session })
        assertEquals(1, core.mailbox.waitingEvents("pair-1", "old"))
        assertTrue(core.follow.stillWanted("new"))
        assertFalse(core.follow.stillWanted("old"))
        woken.clear()
        now += NoticeFollow.SEEN_MS + 1
        gate.record(chat)
        assertTrue("a conversation that stopped calling is left alone", woken.isEmpty())
    }

    @Test fun aClientOnAComputerDoesNotTakeThePhonesIdleConversation() {
        val core = core()
        front = claude().let { it.copy(nodes = it.nodes.dropLast(1)) }
        val line = core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)!!
        assertTrue(line, "not the one answering" in line)
        gate.record(chat)
        assertTrue(woken.isEmpty())
        front = claude()
        assertTrue("target: registered" in core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)!!)
    }

    @Test fun aDraftTriedTenTimesNotifiesOnceUntilTheSessionCallsAgain() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        fun notifications() = (1..10).count { ChatWakeRule.Outcome.DRAFT.notify && core.follow.tellOnce("s1") }
        assertEquals(1, notifications())
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), false)
        assertEquals(1, notifications())
        val waker = java.io.File("src/main/java/kr/kivilab/appbot/NoticeWaker.kt").readText()
        assertEquals("every notification goes through tellOnce", 1, Regex("tap\\(app, target\\.app\\)").findAll(waker).count())
    }

    @Test fun aSecondSessionDoesNotTakeTheFirstOnesConversation() {
        val core = core()
        core.follow.follow("t", null, "first", "claude-ai", setOf(chat), true)
        val line = core.follow.follow("t", null, "second", "claude-ai", setOf(chat), true)!!
        assertTrue(line, "another session" in line)
        gate.record(chat)
        assertEquals(listOf("first"), woken.map { it.session })
    }

    @Test fun theSubscribeStepIsOwedOnlyAfterTheOtherLocksAndAgainByANewSessionId() {
        val g = McpActionGate().apply { listRequired = true; setRequired(RequiredSkills("v1", mapOf("on-load" to "a".repeat(64)))) }
        fun lock(session: String, tool: String) = (g.check(session, tool, org.json.JSONObject(), true) as? McpActionGate.Decision.Refuse)?.lock
        assertEquals("skills", lock("s", "ai_recv"))
        assertEquals("skills", lock("s", "a11y_tap"))
        g.recordRead("s", "on-load", null, null)
        assertEquals("intent", lock("s", "ai_recv"))
        assertEquals("intent", lock("s", "a11y_tap"))
        g.recordSearch("s", 3)
        assertEquals("subscribe", lock("s", "a11y_tap"))
        assertNull(lock("s", "ai_recv"))
        assertNull(lock("s", "a11y_tap"))
        g.recordRead("new-id", "on-load", null, null)
        g.recordSearch("new-id", 3)
        assertEquals("subscribe", lock("new-id", "a11y_tap"))
    }

    @Test fun aDefaultTitleIsNotRegisteredUntilTheConversationHasItsOwn() {
        val core = core()
        for (title in listOf("New chat", "새 채팅")) {
            front = claude(title)
            assertTrue(title, "default title" in core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)!!)
        }
        front = claude()
        assertTrue("target: registered" in core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)!!)
    }

    @Test fun aSubscribeCallUnderAnotherSessionIdIsNeverAskedForTwice() {
        val g = McpActionGate().apply { listRequired = true; setRequired(RequiredSkills("v1", mapOf("on-load" to "a".repeat(64)))) }
        fun lock(session: String, tool: String, caller: String = "c1") =
            (g.check(session, tool, org.json.JSONObject(), true, caller) as? McpActionGate.Decision.Refuse)?.lock
        g.recordRead("x", "on-load", null, null); g.recordSearch("x", 3)
        assertEquals("subscribe", lock("x", "a11y_tap"))
        assertEquals("another caller's call does not count", "skills", lock("z", "ai_recv", "c2"))
        assertEquals("subscribe", lock("x", "a11y_tap"))
        lock("y", "ai_recv") // the call arrives under an id the read was not credited to
        assertNull(lock("x", "a11y_tap"))
    }

    @Test fun untilTheSubscribeCallOnlyTheWaysOutAreOpen() {
        val g = McpActionGate()
        fun refused(tool: String, vararg argv: String, notices: Boolean = true) = g.check("s", tool,
            org.json.JSONObject().put("args", org.json.JSONArray(argv.toList())), notices) is McpActionGate.Decision.Refuse
        g.recordRead("s", "on-load", null, null)
        g.markOnloadServed("s"); g.recordSearch("s", 3) // the other locks are satisfied first
        assertFalse("a caller that cannot follow is not gated", refused("a11y_tree", notices = false))
        for (tool in listOf("a11y_tree", "a11y_click", "app_list")) assertTrue(tool, refused(tool))
        for (tool in listOf("ai_ack", "ai_status", "ai_list", "core_status", "task_status")) assertFalse(tool, refused(tool))
        for (verb in listOf("read", "search", "list")) assertFalse(verb, refused("wkappbot_cli", "skill", verb, "on-load"))
        assertFalse(refused("wkappbot_cli", "ai", "ack", "1"))
        assertFalse(g.subscribed("s"))
        val text = (g.check("s", "a11y_tree", org.json.JSONObject(), true) as McpActionGate.Decision.Refuse).text
        assertTrue(text, text.endsWith("ai_recv {\"timeoutMs\":0}"))
        assertFalse(refused("ai_recv"))
        assertFalse(refused("a11y_tree"))
    }

    @Test fun theRegistrationOutlivesARestart() {
        core().follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        front = null
        val restarted = core()
        assertTrue("target: registered" in restarted.follow.follow("t", null, "s1", null, setOf(chat), true)!!)
        gate.record(chat)
        assertEquals("Trip plan", woken.single().title)
    }

    @Test fun aNoticeDuringAToolCallCannotStopEitherThread() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        val one = thread(isDaemon = true) { repeat(3_000) { gate.record(chat) } }
        val two = thread(isDaemon = true) {
            repeat(3_000) { core.follow.follow("t", null, "s1", "claude-ai", if (it % 2 == 0) setOf(chat) else setOf(chat, "com.other.app"), true) }
        }
        one.join(20_000); two.join(20_000)
        assertFalse("a thread is stuck", one.isAlive || two.isAlive)
    }

    @Test fun theChatAppsOwnNotificationIsListedButDoesNotWakeIt() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf("com.anthropic.claude"), true)
        gate.record("com.anthropic.claude")
        assertEquals(1, core.mailbox.waitingEvents("pair-1", "s1"))
        assertTrue(woken.isEmpty())
    }

    @Test fun aPollingSessionIsNotWokenAndItsSeatFollowsTheJournalKey() {
        val core = core()
        val seat = LocalAiTools.journalId("s1")
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        val registered = core.mailbox.peers().single { it.name.startsWith("claude-ai") }
        gate.record(chat)
        assertEquals(listOf("s1"), woken.map { it.session })
        woken.clear()
        // ai_recv subscribes the journal-id seat (the dispatcher passes the journal id as the seat key)
        core.mailbox.receive("pair-1", seat, alsoSession = "s1")
        assertTrue(core.mailbox.polling("pair-1", seat))
        gate.record(chat)
        assertTrue("a polling session is not woken", woken.isEmpty())
        // a message to the subscribed seat is what stillWanted counts (it used to be looked up under the raw session id)
        assertTrue(core.mailbox.send(null, registered.id, "ping", "k-poll").ok)
        assertEquals(core.mailbox.waiting("pair-1", "s1") + 1, core.mailbox.waiting("pair-1", seat, "s1"))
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
        // Of two refused ones, the newer is the one that runs.
        var newer = 0
        now += 1
        wake.offer("b", { true }) { }
        wake.offer("b", { false }) { }
        wake.offer("b", { true }) { newer++ }
        now += WakeDebounce.INTERVAL_MS
        later.removeAt(0).second()
        assertEquals(1, newer)
        wake.offer("a", { wanted }) { runs++ }
        assertEquals(3, runs)
        now += 1
        wake.offer("a", { wanted }) { runs++ }
        wanted = false
        now += WakeDebounce.INTERVAL_MS
        later.removeAt(0).second()
        assertEquals(3, runs)
    }

    @Test fun anAiSendToAFollowedConversationThatIsNotPollingReachesTheBellNudgePath() {
        val core = core()
        core.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        val registered = core.mailbox.peers().single { it.name.startsWith("claude-ai") }
        val seat = LocalAiTools.journalId("s1")
        assertTrue(core.mailbox.send(null, registered.id, "ping", "k-bell").ok)
        assertEquals(listOf("s1"), messageWoken.map { it.session })
        assertEquals("Trip plan", messageWoken.single().title)
        assertTrue("a queued ai_send is not a device notice", woken.isEmpty())
        assertEquals("the message waits in that seat's unacked ids", 1, core.mailbox.unackedIds("pair-1", seat, "s1").size)
        // The same message retried with the same request id queues nothing new and wakes nobody again.
        messageWoken.clear()
        assertTrue(core.mailbox.send(null, registered.id, "ping", "k-bell").ok)
        assertTrue(messageWoken.isEmpty())
        // A polling conversation reads by itself and is not nudged.
        core.mailbox.receive("pair-1", seat, alsoSession = "s1")
        assertTrue(core.mailbox.send(null, registered.id, "pong", "k-bell-2").ok)
        assertTrue("a polling session is not nudged by an ai_send", messageWoken.isEmpty())
    }

    @Test fun withNoMessageWakeWiredAnAiSendStartsNoNoticeWake() {
        val quiet = AiNotificationCore(resolver = resolver, ownPackage = { "kr.kivilab.appbot" }, sendGate = { null },
            onWakeQueued = { _, _ -> }, events = gate, store = store, screen = { front },
            onNoticeWake = { woken.add(it) }, clock = { now })
        quiet.follow.follow("t", null, "s1", "claude-ai", setOf(chat), true)
        val registered = quiet.mailbox.peers().single { it.name.startsWith("claude-ai") }
        assertTrue(quiet.mailbox.send(null, registered.id, "ping", "k-quiet").ok)
        assertTrue("the bell nudge off leaves the notice wake as it was", woken.isEmpty())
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
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> }, events = gate, store = store, screen = { looked++; lookedAt = System.nanoTime(); front })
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
        assertFalse("phone notices" in cli("a11y", "tree"))
        assertFalse("follows phone notices" in cli("skill", "read", "on-load"))
        assertTrue("nothing before the subscribe call", gate.record(chat).isEmpty())
        assertEquals("the skill read looks at no screen", 0, looked)
        val asked = System.nanoTime()
        val sub = send("tools/call", org.json.JSONObject().put("name", "ai_recv").put("arguments", org.json.JSONObject().put("timeoutMs", 1_500)))
        assertTrue("the screen is read before the wait", looked == 1 && (lookedAt - asked) / 1_000_000 < 1_000)
        assertTrue(sub, "follows phone notices" in sub)
        assertEquals(1, gate.record(chat).size)
        val other = cli("a11y", "tree")
        assertTrue(other, "1 notices waiting: ai_recv" in other)
        assertFalse(other, "notification_arrived" in other)
        val got = send("tools/call", org.json.JSONObject().put("name", "ai_recv").put("arguments", org.json.JSONObject().put("timeoutMs", 0)))
        assertTrue(got, "notification_arrived" in got && chat in got)
    }

    @Test fun aFileReceiptSessionPassesItsFirstActionAndCallingAiRecvRegistersItsFollow() {
        val token = "test-token-0123456789"
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(token, "tester") }
        val hash = "b".repeat(64)
        // The AI app's sealed session file: another session of the same app read on-load and searched.
        val receipts = object : McpActionGate.Receipts {
            private val reads = HashMap<String, McpActionGate.Receipt>()
            private var searched: Long? = null
            override fun saveRead(session: String, id: String, hash: String, version: String, atMs: Long) {
                reads[id] = McpActionGate.Receipt(version, hash, atMs)
            }
            override fun saveSearch(session: String, words: Int, atMs: Long) { searched = atMs }
            override fun read(session: String, id: String, now: Long) = reads[id]
            override fun searchedAt(session: String, now: Long) = searched
        }
        registry.gate.listRequired = true
        registry.gate.setRequired(RequiredSkills("v1", mapOf("on-load" to hash)))
        val dir = java.nio.file.Files.createTempDirectory("follow-receipt").toFile()
        val sessions = McpSessionIds()
        val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "kr.kivilab.appbot" }, sendGate = { null }, onWakeQueued = { _, _ -> },
            events = gate, store = store, screen = { front })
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
        // The dispatcher wires its own receipt log at construction; this test stands in the app's sealed session file.
        registry.gate.receipts = receipts
        assertTrue(registry.gate.recordRead("earlier-session", "on-load", hash, "v1"))
        assertTrue(registry.gate.recordSearch("earlier-session", 4))
        val session = sessions.open(SessionLog.ownerKey(token))
        fun send(method: String, params: org.json.JSONObject) = dispatcher.dispatch(org.json.JSONObject().put("jsonrpc", "2.0").put("id", 1)
            .put("method", method).put("params", params).toString(), token, sessionHeader = session).toString()
        send("initialize", org.json.JSONObject().put("clientInfo", org.json.JSONObject().put("name", "claude-ai")))
        // 1) fresh session with only the app's file receipt: its first action passes, no subscribe refusal.
        val first = send("tools/call", org.json.JSONObject().put("name", "wkappbot_cli")
            .put("arguments", org.json.JSONObject().put("args", org.json.JSONArray(listOf("a11y", "tree")))))
        assertFalse(first, "REFUSED" in first)
        assertFalse("not subscribed yet", registry.gate.subscribed(session))
        val seat = LocalAiTools.journalId(session)
        assertTrue("no follow target before the subscribe call", notify.follow.targetForSeat(seat) == null)
        // 2) the session itself calls ai_recv: credited, and follow(detect = true) registers its follow target.
        val sub = send("tools/call", org.json.JSONObject().put("name", "ai_recv").put("arguments", org.json.JSONObject().put("timeoutMs", 0)))
        assertTrue(sub, "Wake target: registered" in sub)
        assertTrue("ai_recv credited the subscribe call", registry.gate.subscribed(session))
        // The session is polling right after its ai_recv, so it is no wake target *now*; its registered conversation is what the bell reads.
        assertEquals("Trip plan", notify.follow.titleForSeat(seat, "com.anthropic.claude"))
        assertEquals("com.anthropic.claude", notify.follow.targetForSeat(seat)?.app)
    }
}
