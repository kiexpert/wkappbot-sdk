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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Read-only `agent usage` / `Agent.cmd --usage`: real server figures only, `unverified` with no percent otherwise. */
class AgentUsageTest {
    private fun payload(used: Double, seconds: Int, resetAt: Long? = null, resetAfter: Long? = null): String {
        val o = JSONObject().put("used_percent", used).put("limit_window_seconds", seconds)
        if (resetAt != null) o.put("reset_at", resetAt)
        if (resetAfter != null) o.put("reset_after_seconds", resetAfter)
        return o.toString()
    }

    private fun whamBody(): String = JSONObject().put("plan_type", "plus").put("rate_limit", JSONObject()
        .put("primary_window", JSONObject(payload(5.0, 18000, resetAt = 1790000000L)))
        .put("secondary_window", JSONObject(payload(22.0, 604800, resetAt = 1790500000L)))).toString()

    @Test
    fun whamUsageBodyGivesWeeklyAndSessionRemainingFromTheServersUsedPercent() {
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), whamBody())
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
        val windows = answer.getJSONArray("windows")
        assertEquals(2, windows.length())
        assertEquals("fiveHour", windows.getJSONObject(0).getString("kind"))
        assertEquals("weekly", windows.getJSONObject(1).getString("kind"))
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
        assertEquals("weekly", answer.getJSONArray("windows").getJSONObject(0).getString("kind"))
    }

    @Test
    fun aWindowThatIsNotNearFiveHoursKeepsItsOwnLengthAndIsNotCalledFiveHour() {
        val day = JSONObject().put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(40.0, 86400, resetAt = 1790500000L)))
            .put("secondary_window", JSONObject.NULL)).toString()
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), day)
        assertEquals("verified", answer.getString("status"))
        assertTrue("a one-day window is not a 5-hour window", answer.isNull("fiveHour") && answer.isNull("weekly"))
        val w = answer.getJSONArray("windows").getJSONObject(0)
        assertEquals("window", w.getString("kind"))
        assertEquals(1440, w.getInt("windowMinutes"))
        assertEquals(60.0, w.getDouble("remainingPct"), 0.0001)
        assertTrue(answer.getString("message").contains("window 1440m 60.0% left"))
        val unknown = JSONObject().put("rate_limit", JSONObject()
            .put("primary_window", JSONObject().put("used_percent", 10.0)).put("secondary_window", JSONObject.NULL)).toString()
        val noLength = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), unknown)
        assertEquals("verified", noLength.getString("status"))
        assertTrue(noLength.isNull("fiveHour"))
        assertEquals("window", noLength.getJSONArray("windows").getJSONObject(0).getString("kind"))
    }

    @Test
    fun aFullDayWindowIsWeeklyAndAFifteenMinuteWindowIsNotFiveHour() {
        val now = 1_000_000L
        assertEquals("weekly", AgentUsage.kindOf(AgentUsage.Window(50.0, 50.0, 10080, null)))
        assertEquals("fiveHour", AgentUsage.kindOf(AgentUsage.Window(50.0, 50.0, 300, null)))
        assertEquals("fiveHour", AgentUsage.kindOf(AgentUsage.Window(50.0, 50.0, 240, null)))
        assertEquals("window", AgentUsage.kindOf(AgentUsage.Window(50.0, 50.0, 1440, null)))
        assertEquals("window", AgentUsage.kindOf(AgentUsage.Window(50.0, 50.0, 900, null)))
        assertEquals("window", AgentUsage.kindOf(AgentUsage.Window(50.0, 50.0, null, now)))
        val nineHundred = JSONObject().put("rate_limit", JSONObject()
            .put("primary_window", JSONObject(payload(10.0, 900, resetAt = 1790000000L))).put("secondary_window", JSONObject.NULL)).toString()
        assertTrue(AgentUsage.fromWhamUsage("codex", 200, emptyMap(), nineHundred).isNull("fiveHour"))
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
        assertEquals(0, refused.getJSONArray("windows").length())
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
    fun balanceSnapshotWithRealRemainingPctAndARecordedTimeIsVerified() {
        val text = JSONObject().put("source", "codex-cli-status").put("capturedAt", 1790000000L)
            .put("weekly", JSONObject().put("remainingPct", 78.0).put("resetAt", 1790500000L).put("windowHours", 168))
            .put("fiveHour", JSONObject().put("remainingPct", 95.0).put("resetAt", 1790300000L).put("windowHours", 5)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", text, nowSeconds = 1790000000L, liveReason = "usage_endpoint_status_401")
        assertEquals("verified", answer.getString("status"))
        assertEquals("codex-cli-status", answer.getString("source"))
        assertEquals("2026-09-21T14:13:20Z", answer.getString("asOf"))
        assertEquals("usage_endpoint_status_401", answer.getString("liveReason"))
        assertEquals(78.0, answer.getJSONObject("weekly").getDouble("remainingPct"), 0.0001)
        assertEquals(10080, answer.getJSONObject("weekly").getInt("windowMinutes"))
        assertEquals(95.0, answer.getJSONObject("fiveHour").getDouble("remainingPct"), 0.0001)
    }

    @Test
    fun sqliteAutoUsedOnlySnapshotNeverCalculatesAPercent() {
        val text = JSONObject().put("source", "sqlite-auto").put("capturedAt", 1790000000L)
            .put("weekly", JSONObject().put("tokM", 6.15).put("resetAt", 1790500000L).put("topModel", "gpt-5"))
            .put("fiveHour", JSONObject().put("tokM", 0.4)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", text, nowSeconds = 1790000000L)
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
        val text = JSONObject().put("source", "codex-cli-status").put("capturedAt", 1790000000L)
            .put("weekly", JSONObject().put("remainingPct", 344)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", text, nowSeconds = 1790000000L)
        assertEquals("unverified", answer.getString("status"))
        assertEquals("remaining_pct_out_of_range", answer.getString("reason"))
        assertFalse(answer.toString().contains("344"))
        val unreadable = AgentUsage.fromBalanceJson("codex", "")
        assertEquals("invalid_balance_snapshot", unreadable.getString("reason"))
    }

    @Test
    fun aSnapshotWithNoRecordedTimeOrAPassedResetIsUnverifiedWithTheLiveReason() {
        val now = 1790600000L
        val noTime = JSONObject().put("source", "codex-cli-status")
            .put("weekly", JSONObject().put("remainingPct", 78.0).put("resetAt", 1790900000L)).toString()
        val unknown = AgentUsage.fromBalanceJson("codex", noTime, nowSeconds = now, liveReason = "not_signed_in")
        assertEquals("unverified", unknown.getString("status"))
        assertEquals("snapshot_time_unknown", unknown.getString("reason"))
        assertEquals("not_signed_in", unknown.getString("liveReason"))
        assertTrue(unknown.isNull("weekly"))
        val passed = JSONObject().put("source", "codex-cli-status").put("capturedAt", 1789000000L)
            .put("weekly", JSONObject().put("remainingPct", 78.0).put("resetAt", 1790500000L)).toString()
        val expired = AgentUsage.fromBalanceJson("codex", passed, nowSeconds = now, liveReason = "usage_endpoint_status_403")
        assertEquals("unverified", expired.getString("status"))
        assertEquals("snapshot_expired", expired.getString("reason"))
        assertEquals("usage_endpoint_status_403", expired.getString("liveReason"))
        assertEquals("2026-09-10T00:26:40Z", expired.getString("asOf"))
        assertTrue(expired.isNull("weekly"))
    }

    @Test
    fun withSnapshotPrefersLiveAndAnnotatesARecentlyRecordedSnapshot() {
        val now = 1790000000L
        val verified = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), whamBody())
        assertEquals(verified, ChatGptUsage.withSnapshot(verified, "{}", now * 1000))
        val live = AgentUsage.unverified("codex", "not_signed_in", "not signed in")
        val fresh = JSONObject().put("source", "codex-cli-status").put("capturedAt", 1790000000L)
            .put("weekly", JSONObject().put("remainingPct", 78.0).put("resetAt", 1790500000L)).toString()
        val fromSnapshot = ChatGptUsage.withSnapshot(live, fresh, now * 1000)
        assertEquals("verified", fromSnapshot.getString("status"))
        assertEquals("not_signed_in", fromSnapshot.getString("liveReason"))
        assertEquals("2026-09-21T14:13:20Z", fromSnapshot.getString("asOf"))
        val stale = JSONObject().put("source", "codex-cli-status").put("capturedAt", 1780000000L)
            .put("weekly", JSONObject().put("remainingPct", 78.0).put("resetAt", 1780500000L)).toString()
        val expired = ChatGptUsage.withSnapshot(live, stale, now * 1000)
        assertEquals("unverified", expired.getString("status"))
        assertEquals("snapshot_expired", expired.getString("reason"))
        assertEquals("not_signed_in", expired.getString("liveReason"))
        assertEquals("no snapshot keeps the live answer", live, ChatGptUsage.withSnapshot(live, null, now * 1000))
        assertEquals("unreadable snapshot keeps the live answer", live, ChatGptUsage.withSnapshot(live, "not json", now * 1000))
    }

    @Test
    fun jsonNullValuesAreAbsentAndHugeOrBadResetOrLengthValuesNeverCrash() {
        val body = JSONObject().put("plan_type", JSONObject.NULL).put("rate_limit", JSONObject()
            .put("primary_window", JSONObject().put("used_percent", 5.0).put("limit_window_seconds", 18000).put("reset_at", 99_999_999_999_999L))
            .put("secondary_window", JSONObject(payload(22.0, 604800, resetAt = 99_999_999_999_999L)))).toString()
        val answer = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), body)
        assertEquals("verified", answer.getString("status"))
        assertFalse("a JSON null plan_type is not the text null", answer.has("planType"))
        assertFalse("a reset time past 2100 is dropped, never passed to Instant", answer.getJSONObject("weekly").has("resetsAt"))
        assertFalse(answer.getJSONObject("weekly").has("resetAt"))
        val huge = JSONObject().put("rate_limit", JSONObject()
            .put("primary_window", JSONObject().put("used_percent", 1.0).put("limit_window_seconds", 18000).put("reset_after_seconds", 1e18))).toString()
        val a2 = AgentUsage.fromWhamUsage("codex", 200, emptyMap(), huge, nowSeconds = 1000)
        assertFalse(a2.getJSONObject("fiveHour").has("resetsAt"))
        val h = mapOf("x-codex-primary-used-percent" to "10", "x-codex-primary-window-minutes" to "NaN",
            "x-codex-secondary-used-percent" to "20", "x-codex-secondary-window-minutes" to "0")
        val a3 = AgentUsage.fromWhamUsage("codex", 200, h, "{}")
        assertTrue("unusable lengths are not called fiveHour", a3.isNull("fiveHour") && a3.isNull("weekly"))
        assertEquals("window", a3.getJSONArray("windows").getJSONObject(0).getString("kind"))
        val b64 = { s: String -> Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray()) }
        val nullClaim = JSONObject().put("chatgpt_account_id", JSONObject.NULL).toString()
        assertNull("a JSON null account id is not the text null", AgentUsage.accountIdFromIdToken(b64("{}") + "." + b64(nullClaim) + ".sig"))
        val fallback = JSONObject().put("https://api.openai.com/auth", JSONObject().put("chatgpt_account_id", JSONObject.NULL))
            .put("chatgpt_account_id", "acct_top").toString()
        assertEquals("acct_top", AgentUsage.accountIdFromIdToken(b64("{}") + "." + b64(fallback) + ".sig"))
    }

    @Test
    fun aBalanceSnapshotAcceptsIsoAndMillisResetAtAndANullSource() {
        val iso = JSONObject().put("source", JSONObject.NULL).put("capturedAt", 1790000000L)
            .put("weekly", JSONObject().put("remainingPct", 50.0).put("resetAt", "2026-09-27T09:06:40Z"))
            .put("fiveHour", JSONObject().put("remainingPct", 90.0).put("resetAt", 1790300000000L)).toString()
        val answer = AgentUsage.fromBalanceJson("codex", iso, nowSeconds = 1790000000L)
        assertEquals("verified", answer.getString("status"))
        assertEquals("codex-balance", answer.getString("source"))
        assertEquals(1790500000L, answer.getJSONObject("weekly").getLong("resetsAt"))
        assertEquals(1790300000L, answer.getJSONObject("fiveHour").getLong("resetsAt"))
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
        val network = FakeNetwork(200, emptyMap(), whamBody(), refreshJson = refreshJson("new-access"))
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
    fun twoCallersRenewAnExpiringSignInOnceAndBothGetTheNewToken() {
        val now = 2_000_000L
        val expiring = ChatGptToken("client-1", "old-access", "refresh-1", "", now + 1000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE))
        val store = Store(expiring)
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val refreshes = AtomicInteger()
        val usageAuth = Collections.synchronizedList(ArrayList<String>())
        val network = object : ChatGptNetwork {
            override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
                if (request.url == ChatGptPlanAuth.TOKEN_URL) {
                    refreshes.incrementAndGet()
                    refreshStarted.countDown()
                    releaseRefresh.await(5, TimeUnit.SECONDS)
                    return ChatGptHttpResponse(200, emptyMap(), refreshJson("new-access"))
                }
                usageAuth += request.headers["Authorization"].orEmpty()
                return ChatGptHttpResponse(200, emptyMap(), whamBody())
            }
            override fun openLines(request: ChatGptHttpRequest): ChatGptLineReader = throw UnsupportedOperationException()
        }
        val answers = arrayOfNulls<JSONObject>(2)
        val first = Thread { answers[0] = ChatGptUsage.fetch(network, store, now) }
        first.start()
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
        val second = Thread { answers[1] = ChatGptUsage.fetch(network, store, now) }
        second.start()
        Thread.sleep(200) // the second caller is waiting on the renewal lock while the first refresh is in flight
        releaseRefresh.countDown()
        first.join(5000); second.join(5000)
        assertEquals("one network refresh for both callers", 1, refreshes.get())
        assertEquals("new-access", store.load()!!.accessToken)
        assertEquals("verified", answers[0]!!.getString("status"))
        assertEquals("verified", answers[1]!!.getString("status"))
        assertEquals(listOf("Bearer new-access", "Bearer new-access"), usageAuth.toList())
    }

    @Test
    fun a401WithTheSameStoredTokenRenewsOnceAndAChangedStoreIsKept() {
        val now = 3_000_000L
        val stale = ChatGptToken("client-1", "stale-access", "refresh-1", "", now + 3_600_000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE))
        val store = Store(stale)
        val network = FakeNetwork(200, emptyMap(), whamBody(), refreshJson = refreshJson("fresh-access"))
        val renewed = ChatGptPlanAuth.renew(network, store, stale = stale, force = true, nowMillis = now)
        assertEquals("fresh-access", renewed.accessToken)
        assertEquals(1, network.requests.size)
        // a caller still holding the old token gets the stored renewal without another network refresh
        val again = ChatGptPlanAuth.renew(network, store, stale = stale, force = true, nowMillis = now)
        assertEquals("fresh-access", again.accessToken)
        assertEquals(1, network.requests.size)
        // a token that is not near expiry and got no 401 is returned as is, never refreshed (even with stale set)
        val store2 = Store(ChatGptToken("client-1", "calm-access", "refresh-1", "", now + 3_600_000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE)))
        val calm = ChatGptToken("client-1", "calm-access", "refresh-1", "", now + 3_600_000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE))
        assertEquals("calm-access", ChatGptPlanAuth.renew(network, store2, stale = calm, nowMillis = now).accessToken)
        assertEquals(1, network.requests.size)
    }

    @Test
    fun aSnapshotWithoutResetAtExpiresOneWindowLengthAfterItWasRecorded() {
        val now = 1_790_600_000L
        val old = JSONObject().put("source", "codex-cli-status").put("capturedAt", now - 8 * 24 * 3600L)
            .put("weekly", JSONObject().put("remainingPct", 70.0)).toString()
        val expired = AgentUsage.fromBalanceJson("codex", old, nowSeconds = now)
        assertEquals("unverified", expired.getString("status"))
        assertEquals("snapshot_expired", expired.getString("reason"))
        val fresh = JSONObject().put("source", "codex-cli-status").put("capturedAt", now - 3600L)
            .put("weekly", JSONObject().put("remainingPct", 70.0)).toString()
        val ok = AgentUsage.fromBalanceJson("codex", fresh, nowSeconds = now)
        assertEquals("verified", ok.getString("status"))
        assertEquals(10080, ok.getJSONObject("weekly").getInt("windowMinutes"))
        val oldFive = JSONObject().put("source", "codex-cli-status").put("capturedAt", now - 6 * 3600L)
            .put("fiveHour", JSONObject().put("remainingPct", 70.0)).toString()
        assertEquals("snapshot_expired", AgentUsage.fromBalanceJson("codex", oldFive, nowSeconds = now).getString("reason"))
    }

    @Test
    fun aSignInSavedWhileARenewalIsInFlightStaysTheStoredToken() {
        val now = 4_000_000L
        val expiring = ChatGptToken("client-1", "old-access", "refresh-1", "", now + 1000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE))
        val store = Store(expiring)
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val network = object : ChatGptNetwork {
            override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
                refreshStarted.countDown()
                releaseRefresh.await(5, TimeUnit.SECONDS)
                return ChatGptHttpResponse(200, emptyMap(), refreshJson("renewed-old-account"))
            }
            override fun openLines(request: ChatGptHttpRequest): ChatGptLineReader = throw UnsupportedOperationException()
        }
        val renewed = arrayOfNulls<ChatGptToken>(1)
        val renewThread = Thread { renewed[0] = ChatGptPlanAuth.renew(network, store, nowMillis = now) }
        renewThread.start()
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
        val signIn = ChatGptToken("client-1", "new-sign-in-access", "new-refresh", "", now + 3_600_000L, setOf(ChatGptPlanAuth.REQUIRED_SCOPE))
        val saver = Thread { ChatGptPlanAuth.saveSignIn(store, signIn) }
        saver.start()
        Thread.sleep(200) // the sign-in save waits on the renewal lock and cannot land under the in-flight renewal
        assertEquals("old-access", store.load()!!.accessToken)
        assertTrue("the sign-in save is still waiting on the renewal lock", saver.isAlive)
        releaseRefresh.countDown()
        renewThread.join(5000); saver.join(5000)
        assertEquals("renewed-old-account", renewed[0]!!.accessToken)
        assertEquals("new-sign-in-access", store.load()!!.accessToken)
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
        @Volatile var saved: ChatGptToken? = null
        @Synchronized override fun load() = token
        @Synchronized override fun save(token: ChatGptToken) { this.token = token; saved = token }
    }

    private fun refreshJson(access: String): String = JSONObject()
        .put("access_token", access).put("refresh_token", "refresh-2").put("expires_in", 3600)
        .put("scope", ChatGptPlanAuth.SCOPES).toString()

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
