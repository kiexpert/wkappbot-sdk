package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Read-only `agent usage` / `Agent.cmd --usage`: real server figures only, `unverified` with no percent otherwise. */
class AgentUsageTest {
    private fun payload(used: Double, seconds: Int, resetAt: Long? = null, resetAfter: Long? = null): String {
        val o = JSONObject().put("used_percent", used).put("limit_window_seconds", seconds)
        if (resetAt != null) o.put("reset_at", resetAt)
        if (resetAfter != null) o.put("reset_after_seconds", resetAfter)
        return o.toString()
    }

    @Test
    fun whamUsageBodyGivesWeeklyAndSessionRemainingFromTheServersUsedPercent() {
        val body = JSONObject().put("plan_type", "plus").put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(5.0, 18000, resetAt = 1790000000L)))
            .put("secondary_window", JSONObject(payload(22.0, 604800, resetAt = 1790500000L)))).toString()
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), body)
        assertEquals("verified", answer.getString("status"))
        assertEquals("chatgpt-wham-usage", answer.getString("source"))
        assertEquals("plus", answer.getString("planType"))
        val weekly = answer.getJSONObject("weekly")
        assertEquals(78.0, weekly.getDouble("remainingPct"), 0.0001)
        assertEquals(22.0, weekly.getDouble("usedPct"), 0.0001)
        assertEquals(10080, weekly.getInt("windowMinutes"))
        assertEquals(1790500000L, weekly.getLong("resetsAt"))
        assertEquals("2026-09-27T09:06:40Z", weekly.getString("resetAt"))
        val five = answer.getJSONObject("fiveHour")
        assertEquals(95.0, five.getDouble("remainingPct"), 0.0001)
        assertEquals(300, five.getInt("windowMinutes"))
        assertTrue(answer.getString("message").contains("weekly 78.0% left"))
    }

    @Test
    fun aWeeklyWindowInThePrimarySlotIsStillWeeklyByItsLength() {
        val body = JSONObject().put("plan_type", "pro").put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(30.0, 604800, resetAt = 1790500000L)))
            .put("secondary_window", JSONObject.NULL)).toString()
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), body)
        assertEquals("verified", answer.getString("status"))
        assertEquals(70.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertTrue("a Pro login has no 5-hour window", answer.isNull("fiveHour"))
    }

    @Test
    fun resetAfterSecondsIsUsedWhenTheResponseHasNoResetAt() {
        val body = JSONObject().put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(1.0, 18000, resetAfter = 3600)))
            .put("secondary_window", JSONObject(payload(0.0, 604800, resetAfter = 7200)))).toString()
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), body, nowSeconds = 1000)
        assertEquals(4600L, answer.getJSONObject("fiveHour").getLong("resetsAt"))
        assertEquals(8200L, answer.getJSONObject("weekly").getLong("resetsAt"))
    }

    @Test
    fun whamUsageFallsBackToXCodexResponseHeaders() {
        val headers = mapOf(
            "X-Codex-Primary-Used-Percent" to "10", "x-codex-primary-window-minutes" to "300", "x-codex-primary-reset-at" to "1790000000",
            "x-codex-secondary-used-percent" to "40", "x-codex-secondary-window-minutes" to "10080", "x-codex-secondary-reset-at" to "1790500000")
        val answer = AgentUsage.fromWhamUsage("codex", 200, headers, "{\"plan_type\":\"plus\"}")
        assertEquals("verified", answer.getString("status"))
        assertEquals(60.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals(90.0, answer.getJSONObject("fiveHour").getDouble("remainingPct"), 0.0001)
    }

    @Test
    fun httpErrorAndEmptyResponseAreUnverifiedWithNoPercent() {
        val refused = AgentUsage.fromWhamUsage("codex", 401, emptyMap(), "")
        assertEquals("unverified", refused.getString("status"))
        assertEquals("usage_endpoint_status_401", refused.getString("reason"))
        assertTrue(refused.isNull("weekly") && refused.isNull("fiveHour"))
        assertFalse(refused.toString().contains("%"))
        val empty = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), "{}")
        assertEquals("unverified", empty.getString("status"))
        assertEquals("no_usage_in_response", empty.getString("reason"))
        assertFalse(empty.toString().contains("remainingPct"))
        val garbage = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), "not json")
        assertEquals("invalid_usage_response", garbage.getString("reason"))
    }

    @Test
    fun anOutOfRangeUsedPercentIsNeverTurnedIntoAPercent() {
        val body = JSONObject().put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(140.0, 18000)))
            .put("secondary_window", JSONObject.NULL)).toString()
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), body)
        assertEquals("unverified", answer.getString("status"))
        assertTrue(answer.isNull("fiveHour") && answer.isNull("weekly"))
    }

    @Test
    fun sessionLogLastRateLimitsSnapshotIsUsed() {
        val early = JSONObject().put("type", "event_msg").put("payload", JSONObject().put("type", "token_count")
            .put("rate_limits", JSONObject().put("primary", JSONObject().put("used_percent", 1.0).put("window_minutes", 300))
                .put("secondary", JSONObject().put("used_percent", 10.0).put("window_minutes", 10080)))).toString()
        val last = JSONObject().put("type", "event_msg").put("payload", JSONObject().put("type", "token_count")
            .put("rate_limits", JSONObject().put("limit_id", "codex").put("plan_type", "plus")
                .put("primary", JSONObject().put("used_percent", 62.0).put("window_minutes", 300).put("resets_at", 1790000000L))
                .put("secondary", JSONObject().put("used_percent", 81.0).put("window_minutes", 10080).put("resets_at", 1790500000L)))).toString()
        val log = listOf("{\"type\":\"session_meta\"}", early, "{\"type\":\"response_item\"}", last, "").joinToString("\n")
        val answer = AgentUsage.fromSessionLog("codex", log)
        assertEquals("verified", answer.getString("status"))
        assertEquals("codex-session-log", answer.getString("source"))
        assertEquals(19.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals(38.0, answer.getJSONObject("fiveHour").getDouble("remainingPct"), 0.0001)
        assertEquals(1790500000L, answer.getJSONObject("weekly").getLong("resetsAt"))
        val none = AgentUsage.fromSessionLog("codex", "{\"type\":\"response_item\"}\n")
        assertEquals("unverified", none.getString("status"))
        assertEquals("no_usage_in_output", none.getString("reason"))
    }

    @Test
    fun balanceSnapshotWithRealRemainingPctIsVerified() {
        val text = JSONObject().put("source", "codex-cli-status")
            .put("weekly", JSONObject().put("remainingPct", 78.0).put("resetAt", 1790500000L).put("windowHours", 168))
            .put("fiveHour", JSONObject().put("remainingPct", 95.0).put("resetAt", 1790000000L).put("windowHours", 5)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", text)
        assertEquals("verified", answer.getString("status"))
        assertEquals("codex-cli-status", answer.getString("source"))
        assertEquals(78.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals(10080, answer.getJSONObject("weekly").getInt("windowMinutes"))
        assertEquals(95.0, answer.getJSONObject("fiveHour").getDouble("remainingPct"), 0.0001)
    }

    @Test
    fun sqliteAutoUsedOnlySnapshotNeverCalculatesAPercent() {
        val text = JSONObject().put("source", "sqlite-auto").put("capturedAt", 1790000000L)
            .put("weekly", JSONObject().put("tokM", 6.15).put("resetAt", 1790500000L).put("topModel", "gpt-5"))
            .put("fiveHour", JSONObject().put("tokM", 0.4)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", text)
        assertEquals("unverified", answer.getString("status"))
        assertEquals("limit_unverified", answer.getString("reason"))
        assertEquals("codex-balance", answer.getString("source"))
        assertTrue(answer.isNull("weekly") && answer.isNull("fiveHour"))
        val out = answer.toString()
        assertFalse("USED tokens are never divided by a guessed limit", out.contains("344") || out.contains("%") || out.contains("remainingPct"))
        assertFalse("no token count is echoed as quota", out.contains("6.15"))
    }

    @Test
    fun balanceSnapshotWithOutOfRangeRemainingPctIsUntrusted() {
        val text = JSONObject().put("source", "codex-cli-status").put("weekly", JSONObject().put("remainingPct", 344)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", text)
        assertEquals("unverified", answer.getString("status"))
        assertEquals("remaining_pct_out_of_range", answer.getString("reason"))
        assertFalse(answer.toString().contains("344"))
        val unreadable = AgentUsage.fromBalanceJson("codex", "")
        assertEquals("invalid_balance_snapshot", unreadable.getString("reason"))
    }

    @Test
    fun statusPanelParsesTheLeftPercentAndEmptyOutputIsUnverified() {
        val panel = "\u001B[2m  Weekly limit: [#####-----] 78% left (resets 19:18 on 12 May)\u001B[0m\n" +
            "  5h limit: [#########-] 97% left (resets 14:00)\n"
        val answer = AgentUsage.fromStatusPanel("codex", panel)
        assertEquals("verified", answer.getString("status"))
        assertEquals("codex-cli-status", answer.getString("source"))
        assertEquals(78.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals(97.0, answer.getJSONObject("fiveHour").getDouble("remainingPct"), 0.0001)
        val empty = AgentUsage.fromStatusPanel("codex", "   \n")
        assertEquals("unverified", empty.getString("status"))
        assertEquals("no_usage_in_output", empty.getString("reason"))
    }

    @Test
    fun accountIdComesFromTheIdTokenClaimOnlyWhenSafe() {
        val b64 = { s: String -> Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray()) }
        val claims = JSONObject().put("https://api.openai.com/auth", JSONObject().put("chatgpt_account_id", "acct_123-abc")).toString()
        val jwt = b64("{\"alg\":\"RS256\"}") + "." + b64(claims) + ".sig"
        assertEquals("acct_123-abc", AgentUsage.accountIdFromIdToken(jwt))
        val unsafe = JSONObject().put("chatgpt_account_id", "a b\r\nX-Evil: 1").toString()
        assertNull(AgentUsage.accountIdFromIdToken(b64("h") + "." + b64(unsafe) + ".s"))
        assertNull(AgentUsage.accountIdFromIdToken("not-a-jwt"))
        assertNull(AgentUsage.accountIdFromIdToken(b64("h") + "." + b64("{}") + ".s"))
    }

    @Test
    fun chatGptUsageNeedsASignInAndNeverCallsTheEndpointWithoutOne() {
        val network = FakeNetwork(200, emptyMap(), "")
        val answer = ChatGptUsage.fetch(network, Store(null), nowMillis = 1_000_000L)
        assertEquals("unverified", answer.getString("status"))
        assertEquals("not_signed_in", answer.getString("reason"))
        assertTrue(answer.isNull("weekly") && answer.isNull("fiveHour"))
        assertTrue(network.requests.isEmpty())
    }

    @Test
    fun chatGptUsageRenewsAnExpiringSignInAndReadsTheUsageEndpoint() {
        val b64 = { s: String -> Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray()) }
        val idToken = b64("{}") + "." + b64(JSONObject().put("chatgpt_account_id", "acct_77").toString()) + ".sig"
        val now = 1_000_000L
        val store = Store(ChatGptToken("client-1", "old-access", "refresh-1", idToken, now + 1000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE)))
        val body = JSONObject().put("plan_type", "plus").put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(5.0, 18000, resetAt = 1790000000L)))
            .put("secondary_window", JSONObject(payload(22.0, 604800, resetAt = 1790500000L)))).toString()
        val network = FakeNetwork(200, emptyMap(), body, refreshJson = JSONObject()
            .put("access_token", "new-access").put("refresh_token", "refresh-2").put("expires_in", 3600)
            .put("scope", ChatGptPlanAuth.SCOPES).toString())
        val answer = ChatGptUsage.fetch(network, store, nowMillis = now)
        assertEquals("verified", answer.getString("status"))
        assertEquals(78.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals("new-access", store.saved!!.accessToken)
        assertEquals(2, network.requests.size)
        assertEquals(ChatGptPlanAuth.TOKEN_URL, network.requests[0].url)
        val usage = network.requests[1]
        assertEquals("GET", usage.method)
        assertEquals(ChatGptUsage.ENDPOINT, usage.url)
        assertEquals("Bearer new-access", usage.headers["Authorization"])
        assertEquals("acct_77", usage.headers["ChatGPT-Account-Id"])
        assertFalse(answer.toString().contains("new-access") || answer.toString().contains("acct_77"))
    }

    @Test
    fun chatGptUsageReportsARefusedEndpointWithoutLeakingTheToken() {
        val now = 1_000_000L
        val store = Store(ChatGptToken("client-1", "secret-access-token", "refresh-1", "id-secret", now + 3_600_000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE)))
        val network = FakeNetwork(403, emptyMap(), "")
        val answer = ChatGptUsage.fetch(network, store, nowMillis = now)
        assertEquals("unverified", answer.getString("status"))
        assertEquals("usage_endpoint_status_403", answer.getString("reason"))
        assertTrue(answer.isNull("weekly") && answer.isNull("fiveHour"))
        assertFalse(answer.toString().contains("secret-access-token") || answer.toString().contains("refresh-1"))
    }

    @Test
    fun agentUsageVerbAndFlagParseToAReadOnlyUsageRequest() {
        val read = { _: String -> null }
        assertEquals("codex", (AgentDispatch.parse(listOf("agent", "usage"), read) as AgentDispatch.Parsed.Usage).model)
        assertEquals("codex", (AgentDispatch.parse(listOf("exec", "Agent.cmd", "--usage"), read) as AgentDispatch.Parsed.Usage).model)
        assertEquals("agy", (AgentDispatch.parse(listOf("agent", "usage", "--model", "agy"), read) as AgentDispatch.Parsed.Usage).model)
        assertEquals("codex", (AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "codex", "--usage"), read) as AgentDispatch.Parsed.Usage).model)
        val bad = AgentDispatch.parse(listOf("agent", "usage", "--brief", "x"), read)
        assertEquals("invalid_arguments", (bad as AgentDispatch.Parsed.Error).code)
        val noModel = AgentDispatch.parse(listOf("agent", "usage", "--model"), read)
        assertTrue(noModel is AgentDispatch.Parsed.Error)
        // a sector brief still parses exactly as before
        val brief = "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo it."
        val sector = AgentDispatch.parse(listOf("exec", "Agent.cmd", "--model", "codex", "--brief", brief), read)
        assertNotNull((sector as AgentDispatch.Parsed.Ok).request)
    }

    @Test
    fun theDispatcherAnswersAgentUsageWithoutABriefGuardAndNeverStartsASector() {
        val dir = java.nio.file.Files.createTempDirectory("agent-usage").toFile()
        val token = "test-token-0123456789"
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(token, "tester") }
        val sessions = McpSessionIds()
        val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> })
        val log = SessionLog(java.io.File(dir, "log"), "test")
        val backend = UsageBackend(dir)
        val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
            McpSessionRecorder(registry, { log }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)
        val session = sessions.open(SessionLog.ownerKey(token))
        dispatcher.dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"clientInfo\":{\"name\":\"caller\"}}}", token, sessionHeader = session)
        fun call(vararg words: String) = dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 2)
            .put("method", "tools/call").put("params", JSONObject().put("name", "wkappbot_cli")
                .put("arguments", JSONObject().put("args", JSONArray(words.toList())))).toString(), token, sessionHeader = session).toString()
        // no brief and no skill read: usage is not a sector, so neither the brief guard nor the reflection debt applies
        call("skill", "search", "three", "word", "intent")
        val plain = call("agent", "usage")
        assertTrue(plain, plain.contains("unverified") && plain.contains("no_local_usage_source") && !plain.contains("REFUSED"))
        assertEquals("codex", backend.lastModel)
        backend.next = JSONObject().put("ok", true).put("model", "codex").put("status", "verified")
            .put("source", "chatgpt-wham-usage").put("weekly", JSONObject().put("remainingPct", 78.0))
        val viaFlag = call("exec", "Agent.cmd", "--usage", "--model", "codex")
        assertTrue(viaFlag, viaFlag.contains("verified") && viaFlag.contains("remainingPct") && viaFlag.contains("78"))
        // the sector guard still holds for a real brief after the usage call
        val refused = call("exec", "Agent.cmd", "--model", "codex", "--brief", "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nreview")
        assertTrue(refused, refused.contains("REFUSED[reflection-lock]"))
        assertFalse("no sector ran", backend.started)
    }

    private class UsageBackend(private val dir: java.io.File) : McpBackend {
        var next: JSONObject? = null
        var lastModel: String? = null
        var started = false
        override val debuggable = false
        override fun gateBypassed() = false
        override fun serverVersion() = "test"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
            McpGateStage.textResult("ran", false)
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
        override fun runsLocally(model: String) = true
        override fun localSector(model: String, brief: String, newLogin: Boolean, cli: SectorCli, deliver: (String) -> Unit): JSONObject {
            started = true
            return JSONObject().put("ok", true).put("sectorId", "s")
        }
        override fun agentUsage(model: String): JSONObject { lastModel = model; return next ?: AgentUsage.unverified(model, "no_local_usage_source", "this host has no usage source for $model") }
    }

    private class Store(private var token: ChatGptToken?) : ChatGptTokenStore {
        var saved: ChatGptToken? = null
        override fun load() = token
        override fun save(token: ChatGptToken) { this.token = token; saved = token }
    }

    private class FakeNetwork(
        private val status: Int,
        private val headers: Map<String, String>,
        private val body: String,
        private val refreshJson: String? = null
    ) : ChatGptNetwork {
        val requests = ArrayList<ChatGptHttpRequest>()
        override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
            requests += request
            if (request.url == ChatGptPlanAuth.TOKEN_URL) {
                val json = refreshJson ?: return ChatGptHttpResponse(400, emptyMap(), "")
                return ChatGptHttpResponse(200, emptyMap(), json)
            }
            return ChatGptHttpResponse(status, headers, body)
        }
        override fun openLines(request: ChatGptHttpRequest): ChatGptLineReader = throw UnsupportedOperationException()
    }
}
