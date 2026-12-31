package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** The app parts around the ChatGPT plan module: the sealed sign-in file, the browser sign-in, the sector slot and the command road. */
class ChatGptLocalRoadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun token(access: String = "access-secret") = ChatGptToken("client-1", access, "refresh-secret", "id-secret", 77L, setOf("a", "b"))

    @Test
    fun aSavedSignInComesBackAndTheFileHidesIt() {
        val file = File(tmp.root, "plan/sign-in.bin")
        val vault = ChatGptTokenVault(file) { key }
        assertNull(vault.load())
        vault.save(token("first"))
        vault.save(token())
        val back = vault.load()!!
        assertEquals(listOf("client-1", "access-secret", "refresh-secret", "id-secret"), listOf(back.clientId, back.accessToken, back.refreshToken, back.idToken))
        assertEquals(77L, back.expiresAtMillis)
        assertEquals(setOf("a", "b"), back.scopes)
        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains("secret") || raw.contains("client-1"))
        assertEquals(listOf("sign-in.bin"), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun aDamagedOrForeignFileMeansNotSignedIn() {
        val file = File(tmp.root, "sign-in.bin")
        val vault = ChatGptTokenVault(file) { key }
        vault.save(token())
        val good = file.readBytes()
        file.writeBytes(good.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        assertNull(vault.load())
        file.writeBytes(ByteArray(0))
        assertNull(vault.load())
        file.writeBytes(good)
        assertNull(ChatGptTokenVault(file) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }.load())
        assertNull(ChatGptTokenVault(file) { throw IllegalStateException("no keystore") }.load())
        assertNotNull(vault.load())
        vault.clear()
        assertNull(vault.load())
    }

    @Test
    fun theBrowserSignInSavesOnceAndIgnoresStraysAndWrongStates() {
        val auth = FakeAuth()
        val store = Kept()
        val done = CountDownLatch(1)
        val signIn = ChatGptSignIn(auth, store, File(tmp.root, "host-id"), background = { Thread { it(); done.countDown() }.start() })
        val url = signIn.url()
        assertEquals("the owner may be typing: the waiting sign-in is kept", url, signIn.url())
        val q = query(url)
        auth.nonce = q.getValue("nonce")
        val back = URI(q.getValue("redirect_uri"))
        assertEquals("127.0.0.1", back.host)

        assertTrue(get(back.port, "/favicon.ico").startsWith("HTTP/1.1 404"))
        assertTrue(get(back.port, "/auth/callback?code=stolen&client_id=evil&state=wrong").startsWith("HTTP/1.1 400"))
        assertTrue(auth.requests.isEmpty())
        assertNull(store.kept)

        val page = get(back.port, "/auth/callback?code=the-code&client_id=${auth.clientId}&state=${q["state"]}")
        assertTrue(page, page.startsWith("HTTP/1.1 200"))
        assertFalse(page.contains("the-code") || page.contains("access-new"))
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals("access-new", store.kept!!.accessToken)
        assertEquals(auth.clientId, store.kept!!.clientId)
        assertTrue(auth.requests.any { it.body.contains("code=the-code") && it.body.contains("code_verifier=") })

        val again = query(signIn.url())
        assertEquals("the issued client is used the next time", auth.clientId, again["client_id"])
        assertEquals("one id for this installation", q["ext_agent_host_id"], again["ext_agent_host_id"])
        signIn.cancel()
    }

    @Test
    fun aNewLoginCancelsTheWaitingOneAndMakesFreshStateAndVerifier() {
        val auth = FakeAuth()
        val store = Kept()
        val done = CountDownLatch(1)
        val signIn = ChatGptSignIn(auth, store, File(tmp.root, "host-id"), background = { Thread { it(); done.countDown() }.start() })
        val first = query(signIn.url())
        assertEquals("a plain request keeps the waiting link", first, query(signIn.url()))
        val oldPort = URI(first.getValue("redirect_uri")).port

        val fresh = query(signIn.url(newLogin = true))
        assertNotEquals("a new state", first["state"], fresh["state"])
        assertNotEquals("a new nonce", first["nonce"], fresh["nonce"])
        assertNotEquals("a new PKCE challenge", first["code_challenge"], fresh["code_challenge"])
        assertEquals("the installation keeps its one id", first["ext_agent_host_id"], fresh["ext_agent_host_id"])
        val oldClosed = try { Socket("127.0.0.1", oldPort).close(); false } catch (_: IOException) { true }
        assertTrue("the old listener is closed", oldClosed)
        assertTrue(get(URI(fresh.getValue("redirect_uri")).port, "/favicon.ico").startsWith("HTTP/1.1 404"))

        auth.nonce = fresh.getValue("nonce")
        val page = get(URI(fresh.getValue("redirect_uri")).port, "/auth/callback?code=the-code&client_id=${auth.clientId}&state=${fresh["state"]}")
        assertTrue(page, page.startsWith("HTTP/1.1 200"))
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals("access-new", store.kept!!.accessToken)
        signIn.cancel()
    }

    @Test
    fun aSignInWithAForeignNonceSavesNothing() {
        val auth = FakeAuth().apply { nonce = "another" }
        val store = Kept()
        val signIn = ChatGptSignIn(auth, store, File(tmp.root, "host-id"))
        val q = query(signIn.url())
        val page = get(URI(q.getValue("redirect_uri")).port, "/auth/callback?code=c&client_id=${auth.clientId}&state=${q["state"]}")
        assertTrue(page.startsWith("HTTP/1.1 400"))
        assertNull(store.kept)
        signIn.cancel()
    }

    @Test
    fun oneSectorAtATimeAndTheSlotComesBackAfterAFailure() {
        val delivered = ArrayList<String>()
        val parked = ArrayList<() -> Unit>()
        var runs = 0
        fun road(signed: Boolean = true, play: Boolean = false) = ChatGptDispatch(play, { signed }, { fresh -> if (fresh) "https://sign.in/new" else "https://sign.in" },
            { runs++; if (it == "boom") throw IllegalStateException("model list failed with status 500") else ChatGptSector.Result("answer", 1) },
            { delivered += it }, { "s1" }, { parked += it })

        assertEquals("not_available_in_this_build", road(play = true).start("x").getString("error"))
        val login = road(signed = false).start("x")
        assertEquals("needs_login", login.getString("error"))
        assertEquals("https://sign.in", login.getString("url"))
        assertEquals("https://sign.in/new", road(signed = false).start("x", newLogin = true).getString("url"))
        assertTrue(parked.isEmpty())

        assertTrue(road().start("boom").getBoolean("ok"))
        assertEquals("codex_busy", road().start("x").getString("error"))
        parked.removeAt(0)()
        assertEquals("[sector s1] failed: model list failed with status 500", delivered.last())
        assertTrue(road().start("x").getBoolean("ok"))
        parked.removeAt(0)()
        assertEquals("[sector s1] answer", delivered.last())
        assertEquals(2, runs)
        assertTrue(ChatGptDispatch.isLocal("Codex") && !ChatGptDispatch.isLocal("codex-mini"))
    }

    @Test
    fun onlyReadingCommandsReachTheApp() {
        val ran = ArrayList<List<String>>()
        val road = ChatGptCommands { ran += it; "text" to (it.last() == "bad") }
        for (closed in listOf(listOf(), listOf("exec", "bash", "-c", "id"), listOf("Agent"), listOf("agent", "--model", "codex"), listOf("sh", "id"),
            listOf("ai", "recv"), listOf("a11y", "tree"), listOf("dictation", "status"), listOf("browser", "open", "https://x"), listOf("flow", "run", "x"),
            listOf("git", "push"), listOf("git", "actions", "wait"), listOf("skill"), listOf("skill read on-load"), listOf("SKILL", "read", "x"))) {
            assertTrue("$closed", road.check(closed)!!.startsWith("refused"))
            assertTrue("$closed", road.run(closed) { false }.startsWith("refused"))
        }
        assertTrue(ran.isEmpty())
        assertEquals("text", road.run(listOf("skill", "read", "on-load")) { false })
        assertEquals("failed: text", road.run(listOf("git", "read", "bad")) { false })
        assertTrue(road.run(listOf("version")) { true }.startsWith("refused"))
        assertEquals(2, ran.size)
    }

    @Test
    fun aSectorMeetsTheAppsLocksInItsOwnSessionAndNeverTakesTheCallersMessages() {
        val host = Host(tmp.newFolder())
        val caller = host.initialize()
        host.call(caller, "skill", "search", "three", "word", "intent")
        val brief = "wkappbot skill read gpt-reflection\nwkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nreview"
        val started = host.call(caller, "exec", "Agent.cmd", "--model", "codex", "--brief", brief)
        assertTrue(started, started.contains("sectorId"))
        val cli = host.backend.cli!!

        val (refused, isError) = cli(listOf("git", "pr", "search", "o/r", "x"))
        assertTrue(refused, isError && refused.contains("REFUSED["))
        assertEquals("the caller's own search does not open the sector's lock", 0, host.backend.ran("git"))
        assertFalse(cli(listOf("skill", "search", "read", "open", "changes")).second)
        val mine = host.notify.withCaller(host.token, null) { host.notify.observe(it); it.id }!!
        host.notify.mailbox.notice(mine, caller, "note", "for the caller only")
        host.notify.mailbox.notice(mine, null, "note", "for the pairing")
        val (answer, failed) = cli(listOf("git", "pr", "search", "o/r", "x"))
        assertFalse(answer, failed)
        assertFalse(answer, answer.contains("for the "))
        assertEquals(1, host.backend.ran("git"))
        host.call(caller, "version").let { assertTrue("the caller still gets it: $it", it.contains("for the caller only")) }

        host.registry.revoke(ClientRegistry.digest(host.token))
        assertTrue(cli(listOf("git", "pr", "search", "o/r", "x")).second)
        assertEquals("nothing runs once the pairing is gone", 1, host.backend.ran("git"))
    }

    @Test
    fun aLocalSectorReadsOnLoadThroughThePhoneCatalogueAndThenItsGitReadPasses() {
        val (host, cli, gitRead) = lockedSector()
        // The lock still holds: a git read before the required skill is read is refused and never runs.
        val (blocked, blockedError) = cli(gitRead)
        assertTrue(blocked, blockedError && blocked.startsWith("REFUSED[skills-lock]") && "on-load" in blocked)
        assertEquals(0, host.backend.ran("git"))

        // The phone answers the sector's skill read from its catalogue and its own gate records the read for the sector's session.
        val (read, readError) = cli(listOf("skill", "read", "on-load"))
        assertFalse(read, readError || read.startsWith("REFUSED["))
        assertTrue(read, read.contains("# on-load"))
        assertFalse(cli(listOf("skill", "search", "rank15", "observation", "archive")).second)
        val (allowed, allowedError) = cli(gitRead)
        assertFalse(allowed, allowedError)
        assertEquals("ran", allowed)
        assertEquals(1, host.backend.ran("git"))
    }

    @Test
    fun aRefreshReadWithIfNewerAlsoSatisfiesTheLockForALocalSector() {
        val (host, cli, gitRead) = lockedSector()
        val (read, readError) = cli(listOf("skill", "read", "on-load", "--if-newer"))
        assertFalse(read, readError || read.startsWith("REFUSED["))
        assertTrue(read, read.contains("# on-load"))
        assertFalse(cli(listOf("skill", "search", "rank15", "observation", "archive")).second)
        val (allowed, allowedError) = cli(gitRead)
        assertFalse(allowed, allowedError)
        assertEquals(1, host.backend.ran("git"))
    }

    @Test
    fun aCatalogueFailureNeverOpensTheSkillsLock() {
        val (host, cli, gitRead) = lockedSector()
        host.backend.catalogue = false
        val (read, readError) = cli(listOf("skill", "read", "on-load"))
        assertTrue(read, readError && "unreachable" in read)
        val (blocked, blockedError) = cli(gitRead)
        assertTrue(blocked, blockedError && blocked.startsWith("REFUSED[skills-lock]"))
        assertEquals(0, host.backend.ran("git"))

        // Once the catalogue answers again, the same reads open the lock.
        host.backend.catalogue = true
        assertFalse(cli(listOf("skill", "read", "on-load")).second)
        assertFalse(cli(listOf("skill", "search", "rank15", "observation", "archive")).second)
        val (allowed, allowedError) = cli(gitRead)
        assertFalse(allowed, allowedError)
        assertEquals(1, host.backend.ran("git"))
    }

    /** A release-style gate (required list held) with one verified caller that started a local ChatGPT-plan sector. */
    private fun lockedSector(): Triple<Host, SectorCli, List<String>> {
        val host = Host(tmp.newFolder())
        val caller = host.initialize()
        host.registry.gate.listRequired = true
        host.registry.gate.setRequired(RequiredSkills("v1", mapOf("on-load" to "a".repeat(64))))
        // The caller itself passes the gate the phone enforces in a release build: its own on-load read and intent search.
        assertTrue(host.registry.gate.recordRead(caller, "on-load", null, null))
        assertTrue(host.registry.gate.recordSearch(caller, 3))
        host.call(caller, "ai", "recv", "0") // the caller's one subscribe call
        val brief = "wkappbot skill read gpt-reflection\nwkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nreview"
        val started = host.call(caller, "exec", "Agent.cmd", "--model", "codex", "--brief", brief)
        assertTrue(started, started.contains("sectorId"))
        return Triple(host, host.backend.cli!!, listOf("git", "read", "file",
            "{\"repository_full_name\":\"kiexpert/wkappbot-sdk\",\"path\":\"README.md\"}"))
    }

    @Test
    fun aPairedCodexKeepsItsWorkUntilThisPhoneCanRunTheSector() {
        val host = Host(tmp.newFolder())
        val caller = host.initialize()
        val brief = "wkappbot skill read gpt-reflection\nwkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nreview"
        fun send(): String {
            host.call(caller, "skill", "search", "three", "word", "intent")
            return host.call(caller, "exec", "Agent.cmd", "--model", "codex", "--brief", brief)
        }
        host.backend.ready = false
        send()
        assertNotNull("nobody of that name is paired: the phone answers, with its sign-in request", host.backend.cli)

        host.backend.cli = null
        host.pair("Codex")
        val sent = send()
        assertTrue(sent, sent.contains("sectorId") && sent.contains("Codex"))
        assertNull(host.backend.cli)

        host.backend.ready = true
        send()
        assertNotNull("signed in: the phone runs it", host.backend.cli)
    }

    private class Kept : ChatGptTokenStore {
        @Volatile var kept: ChatGptToken? = null
        override fun load() = kept
        override fun save(token: ChatGptToken) { kept = token }
    }

    /** The sign-in service: a signing key and one token answer. */
    private class FakeAuth : ChatGptNetwork {
        val clientId = "issued-client"
        @Volatile var nonce = ""
        val requests = java.util.Collections.synchronizedList(ArrayList<ChatGptHttpRequest>())
        private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
            requests += request
            if (request.method == "GET") {
                val pub = pair.public as RSAPublicKey
                return ChatGptHttpResponse(200, emptyMap(), JSONObject().put("keys", JSONArray().put(JSONObject().put("kid", "k").put("kty", "RSA")
                    .put("n", b64(pub.modulus.toByteArray())).put("e", b64(pub.publicExponent.toByteArray())))).toString())
            }
            val head = b64("{\"alg\":\"RS256\",\"kid\":\"k\"}".toByteArray())
            val claims = b64(JSONObject().put("iss", "https://auth.openai.com").put("aud", clientId).put("nonce", nonce)
                .put("exp", System.currentTimeMillis() / 1000 + 600).toString().toByteArray())
            val sig = Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update("$head.$claims".toByteArray()) }.sign()
            return ChatGptHttpResponse(200, emptyMap(), JSONObject().put("access_token", "access-new").put("refresh_token", "r").put("expires_in", 60)
                .put("scope", ChatGptPlanAuth.SCOPES).put("id_token", "$head.$claims.${b64(sig)}").toString())
        }
        override fun openLines(request: ChatGptHttpRequest): ChatGptLineReader = throw UnsupportedOperationException()
    }

    /** The phone's real dispatcher over a backend that only records what ran. */
    private class Host(dir: File) {
        val token = "test-token-0123456789"
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(token, "tester") }
        private val sessions = McpSessionIds()
        val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> })
        val backend = Backend(dir)
        private val log = SessionLog(File(dir, "log"), "test")
        private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
            McpSessionRecorder(registry, { log }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

        fun initialize(): String = sessions.open(SessionLog.ownerKey(token)).also {
            dispatcher.dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"clientInfo\":{\"name\":\"caller\"}}}", token, sessionHeader = it)
        }

        fun pair(name: String) {
            registry.addWithToken("other-token-9876543210", name)
            for (t in listOf(token, "other-token-9876543210")) notify.withCaller(t, null) { notify.observe(it) }
        }

        fun call(session: String, vararg words: String): String = dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 2)
            .put("method", "tools/call").put("params", JSONObject().put("name", "wkappbot_cli")
                .put("arguments", JSONObject().put("args", JSONArray(words.toList())))).toString(), token, sessionHeader = session).toString()
    }

    private class Backend(private val dir: File) : McpBackend {
        private val calls = ArrayList<String>()
        var cli: SectorCli? = null
        /** True while the phone's public skill catalogue answers; false makes every catalogue command fail. */
        var catalogue = true
        fun ran(verb: String) = calls.count { it == verb }
        override val debuggable = false
        override fun gateBypassed() = false
        override fun serverVersion() = "test"
        override fun toolList() = JSONArray()
        /** The phone's catalogue road (SkillCatalogue.answer): a read returns the whole body, a search an answer for the words. */
        override fun skillCommand(argv: List<String>): Pair<String, Boolean>? {
            if (!catalogue) return "skill catalogue unreachable: IOException" to true
            return when (argv.getOrNull(1)?.lowercase()) {
                "read", "show" -> "# ${argv[2]}\nthe whole skill body" to false
                "search", "find" -> "matches for " + argv.drop(2).joinToString(" ") to false
                else -> "usage" to true
            }
        }
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?): JSONObject {
            assertFalse(ownerGitOAuth)
            val argv = McpArgs.argvOf(args.opt("args"))
            // The phone core has no skill handler: without a catalogue the command fails as the core answers it.
            if (name == "wkappbot_cli" && McpActionGate.gatewayVerb(argv))
                return McpGateStage.textResult("skill is answered by the gateway (/skills/mcp or /mcp); update the gateway if you see this.", true)
            calls += argv.first()
            return McpGateStage.textResult("ran", false)
        }
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
        var ready = true
        override fun runsLocally(model: String) = ChatGptDispatch.isLocal(model)
        override fun localReady(model: String) = ready
        override fun localSector(model: String, brief: String, newLogin: Boolean, cli: SectorCli, deliver: (String) -> Unit): JSONObject {
            this.cli = cli
            return JSONObject().put("ok", true).put("sectorId", "s")
        }
    }

    @Test
    fun theReflectionLockRunsThroughTheDispatcherForAgentCmd() {
        val host = Host(tmp.newFolder())
        val caller = host.initialize()
        host.call(caller, "skill", "search", "three", "word", "intent")
        val missing = "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nreview"
        val first = host.call(caller, "exec", "Agent.cmd", "--model", "codex", "--brief", missing)
        assertTrue(first, first.contains("REFUSED[reflection-lock]") && first.contains("wkappbot skill read gpt-reflection"))
        val next = host.call(caller, "exec", "Agent.cmd", "--model", "codex", "--brief", missing)
        assertTrue(next, next.contains("REFUSED[reflection-lock]") && next.contains("gpt-reflection"))
        val good = "wkappbot skill read gpt-reflection\n" + missing
        val started = host.call(caller, "exec", "Agent.cmd", "--model", "codex", "--brief", good)
        assertTrue(started, started.contains("sectorId"))
    }

    private fun query(url: String) = url.substringAfter('?').split('&').associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private fun get(port: Int, path: String): String = Socket("127.0.0.1", port).use {
        it.soTimeout = 10_000
        it.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
        String(it.getInputStream().readBytes(), Charsets.UTF_8)
    }
}
