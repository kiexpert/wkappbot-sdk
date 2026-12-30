package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NotificationEventGateTest {
    private var now = 1_800_000_000_000L
    private fun gate(capacity: Int = NotificationEventGate.DEFAULT_CAPACITY, ttlMs: Long = NotificationEventGate.SUBSCRIPTION_TTL_MS) =
        NotificationEventGate({ now }, capacity, ttlMs)

    private fun rule(ruleId: String, pkg: String) = NotificationEventGate.Rule(ruleId, pkg)
    private val kiwoom = "com.kiwoom.smart"
    private val sms = "com.google.android.apps.messaging"
    private val keys = setOf("event", "package", "ruleId", "seq", "ts")

    @Test fun unsubscribedSessionIsRefusedWithSubscriptionRequired() {
        val g = gate()
        // Records before anyone subscribed are never delivered, and nothing is kept for a later subscriber.
        assertTrue(g.record(kiwoom).isEmpty())
        for (id in listOf("s1", null, "")) {
            val r = g.recent(id)
            assertEquals(false, r.getBoolean("ok")); assertEquals("subscription_required", r.getString("error"))
            assertEquals(false, g.detail(id, 1).getBoolean("ok"))
            assertEquals("subscription_required", g.detail(id, 1).getString("error"))
            assertEquals("subscription_required", g.checkSubscription(id).getString("error"))
        }
        g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom)))
        assertTrue("a subscription cannot see events recorded before it", g.record("com.other.app").isEmpty())
        assertEquals(0, g.recent("s1").getInt("count"))
        assertTrue(g.recent("s2").getString("error") == "subscription_required")
    }

    @Test fun onlyAllowedPackagesAreDeliveredAfterSubscription() {
        val g = gate()
        assertTrue(g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom), rule("sms-code", sms))).getBoolean("ok"))
        val first = g.record(kiwoom)
        assertEquals(1, first.size)
        assertEquals("notification_arrived", first[0].getString("event"))
        assertEquals(kiwoom, first[0].getString("package"))
        assertEquals("kiwoom-fill", first[0].getString("ruleId"))
        assertEquals(1L, first[0].getLong("seq")); assertEquals(now, first[0].getLong("ts"))

        assertTrue("a package with no subscribed rule is ignored", g.record("com.evil.app").isEmpty())
        assertTrue(g.record("android").isEmpty())
        assertEquals(1, g.recent("s1").getInt("count"))

        val second = g.record(sms)
        assertEquals(1, second.size); assertEquals("sms-code", second[0].getString("ruleId")); assertEquals(2L, second[0].getLong("seq"))
        val recent = g.recent("s1")
        assertEquals(2, recent.getInt("count")); assertEquals(listOf(kiwoom, sms), (0 until 2).map { recent.getJSONArray("events").getJSONObject(it).getString("package") })
    }

    @Test fun payloadHasEventFactsOnlyAndNoTitleTextOrContentField() {
        // The event class itself carries no field that could hold a title, text or screen content.
        // The Compose compiler plugin adds a static `$stable` int field to public classes, so look at the instance fields only.
        val fields = NotificationEventGate.Event::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }.toSet()
        assertEquals(setOf("packageName", "ruleId", "seq", "ts"), fields)

        val g = gate()
        g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom)))
        val delivered = g.record(kiwoom)
        assertEquals(1, delivered.size)
        val forbidden = listOf("title", "text", "bigText", "subText", "summaryText", "textLines", "content", "body", "message",
            "screen", "screenText", "account", "accountNumber", "password", "code")
        val recent = g.recent("s1").getJSONArray("events").getJSONObject(0)
        val detail = g.detail("s1", 1).getJSONObject("event")
        for (payload in listOf(delivered[0], recent, detail)) {
            assertEquals("event facts only", keys, payload.keySet())
            for (k in forbidden) {
                assertFalse("payload must not carry '$k'", payload.has(k))
                assertNull(payload.opt(k))
            }
            for (k in keys) assertTrue("payload keeps $k", payload.has(k))
        }
        assertFalse(g.recent("s1").getBoolean("contentIncluded"))
        assertFalse(g.detail("s1", 1).getBoolean("contentIncluded"))
        assertTrue(g.recent("s1").getBoolean("readOnly")); assertTrue(g.detail("s1", 1).getBoolean("readOnly"))
        for (k in forbidden) assertFalse("result wrapper must not carry '$k'", g.recent("s1").has(k) || g.detail("s1", 1).has(k))
    }

    @Test fun ringBufferIsFixedSizeAndEvictsOldest() {
        val g = gate(capacity = 3)
        g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom)))
        repeat(5) { g.record(kiwoom) }
        val r = g.recent("s1")
        assertEquals(3, r.getInt("count")); assertEquals(3, r.getInt("retained"))
        val seqs = (0 until 3).map { r.getJSONArray("events").getJSONObject(it).getLong("seq") }
        assertEquals(listOf(3L, 4L, 5L), seqs)
        assertEquals("evicted oldest", "not_found", g.detail("s1", 1).getString("error"))
        assertEquals("not_found", g.detail("s1", 2).getString("error"))
        assertTrue(g.detail("s1", 3).getBoolean("ok"))
        assertEquals(listOf(4L, 5L), (0 until 2).map { g.recent("s1", limit = 2).getJSONArray("events").getJSONObject(it).getLong("seq") })
        repeat(200) { g.record(kiwoom) }
        assertEquals("capacity stays fixed", 3, g.recent("s1", limit = 100).getInt("count"))
    }

    @Test fun sessionsAreSeparated() {
        val g = gate()
        g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom)))
        g.subscribe("s2", listOf(rule("sms-code", sms)))
        assertTrue(g.record(kiwoom).size == 1)
        assertEquals("s2 is subscribed but for another package", 0, g.recent("s2").getInt("count"))
        assertEquals("unsubscribed s3 sees nothing", "subscription_required", g.recent("s3").getString("error"))

        g.record(sms)
        assertEquals(1, g.recent("s1").getInt("count")) // only its own package
        assertEquals(1, g.recent("s2").getInt("count"))
        assertEquals(kiwoom, g.recent("s1").getJSONArray("events").getJSONObject(0).getString("package"))
        assertEquals(sms, g.recent("s2").getJSONArray("events").getJSONObject(0).getString("package"))
        // seq is per session: both first events are seq 1 and detail only resolves inside the calling session's buffer.
        assertEquals(1L, g.detail("s1", 1).getJSONObject("event").getLong("seq"))
        assertEquals(sms, g.detail("s2", 1).getJSONObject("event").getString("package"))
        assertEquals("s3 cannot read s1's event", "subscription_required", g.detail("s3", 1).getString("error"))

        g.unsubscribe("s1")
        assertEquals("subscription_required", g.recent("s1").getString("error"))
        assertEquals(1, g.recent("s2").getInt("count"))
        assertTrue("no delivery after unsubscribe", g.record(kiwoom).isEmpty())
    }

    @Test fun subscriptionExpiresAndResetClearsEverything() {
        val g = gate(ttlMs = 1_000)
        g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom)))
        g.record(kiwoom)
        now += 999
        assertEquals(1, g.recent("s1").getInt("count"))
        now += 2
        assertTrue("an expired subscription receives nothing", g.record(kiwoom).isEmpty())
        assertEquals("subscription_required", g.recent("s1").getString("error"))
        assertEquals("subscription_required", g.checkSubscription("s1").getString("error"))
        assertEquals("subscription_required", g.detail("s1", 1).getString("error"))
        // Renewing on-load works again and starts a fresh buffer.
        assertTrue(g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom))).getBoolean("ok"))
        assertEquals(0, g.recent("s1").getInt("count"))
        g.record(kiwoom)
        assertEquals(1, g.recent("s1").getInt("count"))

        g.reset()
        assertEquals("subscription_required", g.recent("s1").getString("error"))
        assertTrue(g.record(kiwoom).isEmpty())
    }

    @Test fun renewingAnActiveSubscriptionKeepsItsRingAndSequenceNumbers() {
        val g = gate(ttlMs = 1_000)
        assertTrue(g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom))).getBoolean("ok"))
        g.record(kiwoom); g.record(kiwoom)
        now += 600
        // Renew before expiry: the buffer and seq continue, nothing is dropped or renumbered.
        assertTrue(g.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom))).getBoolean("ok"))
        assertEquals(2, g.recent("s1").getInt("count"))
        assertEquals(3L, g.record(kiwoom).single().getLong("seq"))
        assertTrue(g.detail("s1", 1).getBoolean("ok"))
        // A renewal also replaces the rules in place.
        assertTrue(g.subscribe("s1", listOf(rule("sms-code", sms))).getBoolean("ok"))
        assertTrue(g.record(kiwoom).isEmpty())
        assertEquals(4L, g.record(sms).single().getLong("seq"))
        // Past the expiry the old subscription is gone: subscribing again starts a fresh buffer.
        now += 1_001
        assertTrue(g.subscribe("s1", listOf(rule("sms-code", sms))).getBoolean("ok"))
        assertEquals(0, g.recent("s1").getInt("count"))
    }

    @Test fun subscribeValidatesSessionAndRules() {
        val g = gate()
        assertEquals("session_required", g.subscribe(null, listOf(rule("r", kiwoom))).getString("error"))
        assertEquals("session_required", g.subscribe("  ", listOf(rule("r", kiwoom))).getString("error"))
        assertEquals("invalid_rule", g.subscribe("s1", emptyList()).getString("error"))
        assertEquals("invalid_rule", g.subscribe("s1", listOf(rule("bad id", kiwoom))).getString("error"))
        assertEquals("invalid_rule", g.subscribe("s1", listOf(rule("r", "not a package"))).getString("error"))
        assertEquals("too_many_rules", g.subscribe("s1", (1..NotificationEventGate.MAX_RULES + 1).map { rule("r$it", kiwoom) }).getString("error"))
        assertEquals("subscription_required", g.recent("s1").getString("error"))
    }

    @Test fun listenerHookRecordsIntoSharedGateWithoutTouchingText() {
        val shared = NotificationEventGate.shared
        shared.reset()
        try {
            shared.subscribe("s1", listOf(rule("kiwoom-fill", kiwoom)))
            val delivered = NotificationEventGate.record(kiwoom) // the exact call the notification listener makes
            assertEquals(1, delivered.size)
            assertEquals(kiwoom, delivered[0].getString("package"))
            assertFalse(delivered[0].toString().contains("title")); assertFalse(delivered[0].toString().contains("text"))
        } finally {
            shared.reset()
        }
    }

    @Test fun pendingCodeFlowsOtpPathIsUnaffected() {
        val flows = PendingCodeFlows({ now })
        val g = gate()
        g.subscribe("s1", listOf(rule("sms-code", sms)))
        val f = flows.register("owner-a", "github")!!
        val notice = PendingCodeFlows.Notice(sms, "GitHub", "Your GitHub authentication code is 482913.")
        // Same order as the listener hook: the OTP flow is offered first, then only the package name goes to the gate.
        assertSame(f, flows.offer(notice))
        assertEquals("482913", f.code)
        val delivered = g.record(notice.pkg)
        assertEquals(1, delivered.size)
        // The gate event carries no code, title or text, and did not touch the pending-code flow state.
        val json = delivered[0].toString()
        assertFalse(json.contains("482913")); assertFalse(json.contains("GitHub")); assertFalse(json.contains("code is"))
        assertEquals("482913", f.code); assertEquals(sms, f.source); assertEquals(1, flows.pending())
        assertNull("the once-only OTP match is unchanged", flows.offer(notice))
    }
}
