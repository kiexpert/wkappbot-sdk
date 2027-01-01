package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Apps that share one token keep their recordings apart: each reads and writes under the client its session named. */
class CallerScopeTest {
    private val dir: File = Files.createTempDirectory("scope").toFile()
    private val root = File(dir, "sessions")
    private val token = "test-token-0123456789"
    private var kept: String? = null

    /** The phone's own wiring; a second one over the same storage is the app after a restart. */
    private inner class Phone {
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(token, "tester") }
        val ids = McpSessionIds(store = object : McpSessionIds.Store {
            override fun load() = kept
            override fun save(text: String) { kept = text }
        })
        private val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> })

        private fun tool(name: String, args: JSONObject): JSONObject {
            SessionTools.call(root, name, args, CallerScope.current())?.let { return McpGateStage.textResult(it.toString(), false) }
            val argv = McpArgs.argvOf(args.opt("args"))
            return McpGateStage.textResult(when (argv.firstOrNull()) {
                "wkhippo" -> HippoCore.run(root, argv.drop(1), CallerScope.current()).first
                // wkhippo started by a child process: only the launch's token reaches the app
                "child" -> HippoCallers.issue().let { t ->
                    val out = HippoBroker.answer(listOf(t ?: "-") + argv.drop(1)) { a, s -> HippoCore.run(root, a, s) }.first
                    HippoCallers.release(t)
                    out
                }
                else -> "ran"
            }, false)
        }

        private val backend = object : McpBackend {
            override val debuggable = true
            override fun gateBypassed() = true
            override fun serverVersion() = "t"
            override fun toolList() = JSONArray()
            override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) = tool(name, args)
            override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
            override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
            override fun coreBudget(request: String): String? = null
            override fun filesDir() = dir
            override fun flowDir() = File(dir, "flows")
            override fun flowSeal(text: String) = "seal-" + SessionLog.sha(text)
        }
        private val dispatcher = McpDispatcher(registry, ids, notify, LocalAiTools(ids::isLocal, { "host" }),
            McpSessionRecorder(registry, { SessionLog(root, "t") }, { _, _, _, _ -> HarnessVerdict("allow") },
                { it in SessionTools.NAMES || it == "wkappbot_cli" }), backend)

        private fun send(method: String, params: JSONObject, session: String?) = dispatcher.dispatch(
            JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString(), token, sessionHeader = session)!!

        /** A session as the phone issues it, initialized by [client]; null initializes nothing. */
        fun open(client: String?): String = ids.open(SessionLog.ownerKey(token)).also {
            if (client != null) send("initialize", JSONObject().put("clientInfo", JSONObject().put("name", client)), it)
        }

        fun call(session: String?, name: String, args: JSONObject, meta: JSONObject? = null): String {
            val params = JSONObject().put("name", name).put("arguments", args).apply { if (meta != null) put("_meta", meta) }
            val reply = send("tools/call", params, session)
            return reply.optJSONObject("result")?.getJSONArray("content")?.getJSONObject(0)?.getString("text") ?: reply.toString()
        }
        fun initialize(session: String, client: String) { send("initialize", JSONObject().put("clientInfo", JSONObject().put("name", client)), session) }
        /** Leaves one recorded row holding [word]. */
        fun say(session: String?, word: String) = call(session, "speak", JSONObject().put("text", word))
        fun cli(session: String?, vararg words: String) = call(session, "wkappbot_cli", JSONObject().put("args", JSONArray(words.toList())))
        fun listed(session: String?, args: JSONObject = JSONObject(), meta: JSONObject? = null): List<String> =
            JSONObject(call(session, "session_list", args, meta)).getJSONArray("sessions").let { a ->
                (0 until a.length()).map { a.getJSONObject(it).getString("client") + "/" + a.getJSONObject(it).getString("file") }.sorted()
            }
    }

    private fun record(client: String, session: String) = "$client/$session.jsonl"
    private fun where(word: String) = root.walkTopDown().filter { it.extension == "jsonl" && word in it.readText() }.map { it.parentFile.name }.toList()

    @Test fun t1EachClientSeesOnlyItsOwnOnEveryRoad() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        p.say(a, "alpha-word"); p.say(b, "beta-word")
        for ((me, mine, other) in listOf(Triple(a, "app-a" to "alpha", "beta"), Triple(b, "app-b" to "beta", "alpha"))) {
            val (client, word) = mine
            assertEquals(listOf(record(client, me)), p.listed(me))
            assertEquals(1, JSONObject(p.cli(me, "wkhippo", "stats")).getJSONObject("total").getInt("sessions"))
            assertTrue(JSONObject(p.cli(me, "wkhippo", "search", "$word-word")).getInt("matches") > 0)
            assertEquals(0, JSONObject(p.cli(me, "wkhippo", "search", "$other-word")).getInt("matches"))
            assertEquals(1, JSONObject(p.call(me, "session_export", JSONObject())).getJSONObject("totals").getInt("files"))
        }
        // pull: what one client pulled, the other does not see
        val http = object : SessionPull.Http {
            override fun get(url: String, token: String) = 200 to
                if (url.endsWith("/v1/sessions")) """{"sessions":[{"id":"${"0".repeat(32)}~p1"}]}""" else """{"sessionId":"p1","type":"user","uuid":"u1"}""" + "\n"
        }
        val scopeA = CallerScope(SessionLog.ownerKey(token), "app-a", a)
        assertTrue(SessionPull.pull(root, "https://x.example", "t", scopeA, http).getBoolean("ok"))
        assertEquals(2, p.listed(a).size)
        assertEquals(listOf(record("app-b", b)), p.listed(b))
    }

    @Test fun t2ReadingAnotherClientsFileAnswersAsForAMissingOne() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        p.say(a, "alpha-word")
        fun read(file: String) = p.call(b, "session_read", JSONObject().put("client", "app-a").put("file", file))
        assertEquals(read("nothing.jsonl"), read("$a.jsonl"))
        assertEquals("not_found", JSONObject(read("$a.jsonl")).getString("error"))
    }

    @Test fun t3AChildProcessAnswersAsTheDirectCall() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        p.say(a, "alpha-word"); p.say(b, "beta-word")
        for (me in listOf(a, b)) for (words in listOf(listOf("stats"), listOf("search", "word"), listOf("list")))
            assertEquals(p.cli(me, *(listOf("wkhippo") + words).toTypedArray()), p.cli(me, *(listOf("child") + words).toTypedArray()))
        assertEquals(0, JSONObject(p.cli(a, "child", "search", "beta-word")).getInt("matches"))
    }

    @Test fun t4ASessionWithNoClientNeverWritesIntoAnotherClientsFolder() {
        val p = Phone()
        p.say(p.open("app-a"), "alpha-word")
        p.say(p.open(null), "beta-word")
        assertEquals(listOf("unknown"), where("beta-word"))
    }

    @Test fun t5AfterARestartTheSameSessionKeepsItsClient() {
        val before = Phone()
        val a = before.open("app-a")
        before.say(a, "alpha-word")
        val after = Phone()
        after.open("app-b")
        after.say(a, "later-word")
        assertEquals(listOf("app-a"), where("later-word"))
        assertEquals(listOf(record("app-a", a)), after.listed(a))
        assertFalse("no token is kept", token in kept!!)
    }

    @Test fun t6ACallerOfNoClientSeesOnlyItsOwnSession() {
        val p = Phone()
        val one = p.open(null); val two = p.open(null)
        p.say(one, "alpha-word"); p.say(two, "beta-word")
        assertEquals(listOf(record("unknown", one)), p.listed(one))
        assertEquals(listOf(record("unknown", two)), p.listed(two))
        assertEquals(0, JSONObject(p.cli(two, "wkhippo", "search", "alpha-word")).getInt("matches"))
    }

    @Test fun t7TwoSessionsOfOneClientReadEachOther() {
        val p = Phone()
        val first = p.open("app-a"); p.say(first, "alpha-word")
        val second = p.open("app-a")
        assertEquals(listOf(record("app-a", first), record("app-a", second)).sorted(), p.listed(second))
        assertTrue(JSONObject(p.cli(second, "wkhippo", "search", "alpha-word")).getInt("matches") > 0)
    }

    @Test fun t8AnotherNameInArgumentsOrMetaGainsNothing() {
        val p = Phone()
        p.say(p.open("app-a"), "alpha-word")
        val b = p.open("app-b")
        val claim = JSONObject().put("name", "app-a").put("client", "app-a").put("clientName", "app-a")
        val own = listOf(record("app-b", b))
        assertEquals(own, p.listed(b, JSONObject(claim.toString()), JSONObject().put("clientInfo", JSONObject(claim.toString()))))
        // a second initialize on the same session does not rename it
        p.initialize(b, "app-a")
        assertEquals(own, p.listed(b))
    }

    @Test fun t11ACallWithNoNumberIsRecordedAsUnknownNotAsTheLastClient() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        p.say(a, "alpha-word"); p.say(b, "beta-word")
        p.say(null, "loose-word")
        assertEquals(listOf("unknown"), where("loose-word"))
        assertEquals(1, p.listed(null).size)
        assertTrue(p.listed(null).single().startsWith("unknown/"))
    }

    @Test fun t13AMadeUpNumberIsRefusedAndRecordsNothing() {
        val p = Phone()
        p.say(p.open("app-a"), "alpha-word")
        val files = root.walkTopDown().count { it.isFile }
        val answer = p.say("0123456789abcdef0123456789abcdef", "forged-word")
        assertTrue(answer, "do not make up a session number" in answer)
        assertEquals(emptyList<String>(), where("forged-word"))
        assertEquals(files, root.walkTopDown().count { it.isFile })
    }

    private fun Phone.background(session: String?) =
        JSONObject(call(session, "wkappbot_cli", JSONObject().put("args", JSONArray(listOf("slow"))).put("background", true))).getString("task_id")
    private fun Phone.task(session: String?, verb: String, id: String) = JSONObject(call(session, verb, JSONObject().put("task_id", id)))
    private fun Phone.saveFlow(session: String?, name: String): JSONObject {
        cli(session, "app", "launch", "p.q")
        return JSONObject(cli(session, "flow", "save", name, "--last", "1"))
    }
    private fun Phone.flows(session: String?) = JSONObject(cli(session, "flow", "list")).getJSONArray("flows").toString()

    @Test fun t9AnotherAppCannotReadOrCancelATaskAndTheSameAppStillCanAfterAReconnect() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        val task = p.background(a)
        assertEquals("not_found", p.task(b, "task_status", task).getString("error"))
        assertEquals("not_found", p.task(b, "task_cancel", task).getString("error"))
        val again = p.open("app-a")
        assertEquals("done", generateSequence { p.task(again, "task_status", task).getString("status") }.take(500)
            .onEach { if (it == "running") Thread.sleep(10) }.first { it != "running" })
    }

    @Test fun t10AnotherAppNeitherListsNorOverwritesAFlow() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        assertTrue(p.saveFlow(a, "mine").getBoolean("ok"))
        assertEquals("[]", p.flows(b))
        assertFalse(p.saveFlow(b, "mine").getBoolean("ok"))
        for (verb in listOf("show", "run", "rm")) assertFalse(verb, JSONObject(p.cli(b, "flow", verb, "mine")).getBoolean("ok"))
        assertEquals("[\"mine\"]", p.flows(p.open("app-a")))
    }

    @Test fun t10AFlowSavedBeforeStaysTheTokensUntilItsNameIsSavedAgain() {
        val p = Phone()
        val owner = SessionLog.ownerKey(token)
        FlowBook({ "seal-" + SessionLog.sha(it) }) { File(dir, "flows") }
            .save("old", owner, FlowFormat.Flow(emptyList(), listOf(FlowFormat.Step(listOf("app", "launch", "p.q"), confirm = false))))
        val kept = File(dir, "flows/old.owner").readText()
        val a = p.open("app-a"); val b = p.open("app-b")
        for (app in listOf(a, b)) {
            assertEquals("[\"old\"]", p.flows(app))
            assertTrue(p.cli(app, "flow", "run", "old"), JSONObject(p.cli(app, "flow", "run", "old")).getBoolean("ok"))
        }
        assertEquals("running a flow leaves its owner file alone", kept, File(dir, "flows/old.owner").readText())
        assertTrue(p.saveFlow(b, "old").getBoolean("ok"))
        assertEquals("[]", p.flows(a))
    }

    @Test fun aClientThatNamedNothingIsToldToNameItselfAndTakesNoFlowName() {
        val p = Phone()
        fun nameless() = p.open(null).also { p.initialize(it, "") }
        for (session in listOf(nameless(), nameless())) {
            val answer = p.saveFlow(session, "mine")
            assertFalse(answer.toString(), answer.getBoolean("ok"))
            assertTrue(answer.toString(), "clientInfo.name" in answer.getString("error"))
        }
        assertTrue(p.saveFlow(p.open("app-a"), "mine").getBoolean("ok"))
    }

    @Test fun t12ACallWithNoNumberReachesNoAppsRecordingsTasksOrFlows() {
        val p = Phone()
        val a = p.open("app-a"); val b = p.open("app-b")
        p.say(a, "alpha-word"); p.say(b, "beta-word")
        val tasks = listOf(p.background(a), p.background(b))
        p.saveFlow(a, "of-a"); p.saveFlow(b, "of-b")
        assertTrue(p.listed(null).all { it.startsWith("unknown/") })
        for (task in tasks) assertEquals("not_found", p.task(null, "task_status", task).getString("error"))
        assertEquals("[]", p.flows(null))
        for (answer in listOf(p.call(null, "session_list", JSONObject()), p.cli(null, "flow", "list"), p.task(null, "task_status", tasks[0]).toString()))
            assertTrue(answer, CallerScope.NUMBERLESS_NOTE in answer)
        assertFalse(CallerScope.NUMBERLESS_NOTE in p.call(a, "session_list", JSONObject()))
    }

    @Test fun t14OneAppOpeningManySessionsDoesNotPushOutAnother() {
        val p = Phone()
        val a = p.open("app-a")
        repeat(40) { p.open("app-b") }
        assertEquals(listOf(record("app-a", a)), p.listed(a))
    }

    @Test fun t15RecordingsMadeWithoutANumberStay() {
        val p = Phone()
        p.say(null, "loose-word")
        val before = root.walkTopDown().filter { it.isFile }.map { it.path }.toSet()
        p.say(p.open("app-a"), "alpha-word")
        p.listed(null)
        assertTrue(root.walkTopDown().filter { it.isFile }.map { it.path }.toSet().containsAll(before))
        assertEquals(listOf("unknown"), where("loose-word"))
    }

    @Test fun aNumberIssuedBeforeClientsWereSavedTakesTheClientOfItsOwnRecord() {
        val p = Phone()
        val a = p.open("app-a")
        p.say(a, "alpha-word")
        kept = kept!!.lines().joinToString("\n") { it.split(' ').take(3).joinToString(" ") }
        val after = Phone()
        assertEquals(listOf(record("app-a", a)), after.listed(a))
        after.say(a, "later-word")
        assertEquals(listOf("app-a"), where("later-word"))
    }
}
