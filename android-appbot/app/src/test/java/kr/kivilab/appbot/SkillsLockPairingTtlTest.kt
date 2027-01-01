package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkillsLockPairingTtlTest {
    private var now = 1_800_000_000_000L
    private val h1 = "a".repeat(64)
    private val h2 = "b".repeat(64)
    private val p1 = "11111111-1111-4111-8111-111111111111"
    private val p2 = "22222222-2222-4222-8222-222222222222"
    private val tap = JSONObject()
    private fun cli(vararg a: String) = JSONObject().put("args", JSONArray(a.toList()))

    private fun gate(version: String = "v1", hash: String = h1, ttlMs: Long = McpActionGate.PAIRING_TTL_MS) =
        McpActionGate { now }.also {
            it.listRequired = true
            it.setRequired(RequiredSkills(version, mapOf("on-load" to hash)))
            it.setSkillsLockPairingTtl(ttlMs)
        }

    private fun lock(d: McpActionGate.Decision) = (d as McpActionGate.Decision.Refuse).lock

    /** A session of pairing [pairingId] that read on-load under the current list version. */
    private fun readInSession(g: McpActionGate, session: String, pairingId: String = p1) {
        g.noteSessionPairing(session, pairingId)
        assertTrue(g.recordRead(session, "on-load", null, null))
    }

    @Test fun theOptInIsOffByDefaultAndANewSessionOfTheSamePairingStaysLocked() {
        val g = gate(ttlMs = 0L)
        assertEquals(0L, McpActionGate { now }.skillsLockPairingTtlMs)
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
    }

    @Test fun samePairingSameListVersionCountsAt23h59m59sAndExpiresAt24h00m01s() {
        val g = gate()
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        now += 23L * 3600_000 + 59L * 60_000 + 59_000
        assertEquals("intent", lock(g.check("s2", "a11y_tap", tap))) // skills-lock cleared by the pairing receipt; intent-lock stays per session
        now += 2_000
        g.noteSessionPairing("s3", p1)
        assertEquals("skills", lock(g.check("s3", "a11y_tap", tap)))
    }

    @Test fun theExact24HourBoundaryNoLongerCounts() {
        val g = gate()
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        now += McpActionGate.PAIRING_TTL_MS
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
    }

    @Test fun anotherPairingNeverSharesTheReceipt() {
        val g = gate()
        readInSession(g, "s1", p1)
        g.noteSessionPairing("s2", p2)
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
        g.noteSessionPairing("s3", p1)
        assertEquals("intent", lock(g.check("s3", "a11y_tap", tap)))
    }

    @Test fun aSessionWithNoPairingBindingNeverGetsThePairingReceipt() {
        val g = gate()
        readInSession(g, "s1", p1)
        assertEquals("skills", lock(g.check("unbound", "a11y_tap", tap)))
    }

    @Test fun aListVersionChangeInvalidatesThePairingReceiptImmediately() {
        val g = gate()
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        g.setRequired(RequiredSkills("v2", mapOf("on-load" to h2)))
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
    }

    @Test fun aChangedContentHashInvalidatesThePairingReceiptImmediately() {
        val g = gate(version = "v1", hash = h1)
        g.noteSessionPairing("s1", p1)
        assertTrue(g.recordRead("s1", "on-load", h1, "v1"))
        g.noteSessionPairing("s2", p1)
        assertEquals("intent", lock(g.check("s2", "a11y_tap", tap)))
        g.setRequired(RequiredSkills("v1", mapOf("on-load" to h2)))
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
        // a gateway receipt with the old hash does not record for the pairing either
        assertFalse(g.recordRead("s2", "on-load", h1, "v1"))
        g.noteSessionPairing("s3", p1)
        assertEquals("skills", lock(g.check("s3", "a11y_tap", tap)))
    }

    @Test fun clearPairingOnRevokeDeletesTheReceiptAtOnce() {
        val g = gate()
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        g.clearPairing(p1)
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
        // the cleared session binding means a later read on s1 cannot revive another session of the cleared pairing
        assertTrue(g.recordRead("s1", "on-load", null, null))
        g.noteSessionPairing("s3", p1)
        // s3 was bound after the clear, but s1's read was not mirrored (its binding was dropped)
        assertEquals("skills", lock(g.check("s3", "a11y_tap", tap)))
    }

    @Test fun revokingTheTokenClearsItsPairingReceiptThroughTheRegistry() {
        class Mem : TokenStore {
            var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }
        val reg = ClientRegistry(Mem())
        val entry = reg.add("pairing-test")
        reg.gate.listRequired = true
        reg.gate.setRequired(RequiredSkills("v1", mapOf("on-load" to h1)))
        reg.gate.setSkillsLockPairingTtl(McpActionGate.PAIRING_TTL_MS)
        reg.gate.noteSessionPairing("s-old", entry.pairingId)
        assertTrue(reg.gate.recordRead("s-old", "on-load", null, null))
        reg.gate.noteSessionPairing("s-new", entry.pairingId)
        assertEquals("intent", lock(reg.gate.check("s-new", "a11y_tap", JSONObject())))
        reg.revoke(entry.id)
        reg.gate.noteSessionPairing("s-after", entry.pairingId)
        assertEquals("skills", lock(reg.gate.check("s-after", "a11y_tap", JSONObject())))
    }

    @Test fun turningTheOptInOffForgetsEveryPairingReceipt() {
        val g = gate()
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        g.setSkillsLockPairingTtl(0L)
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
        g.setSkillsLockPairingTtl(McpActionGate.PAIRING_TTL_MS)
        assertEquals("skills", lock(g.check("s2", "a11y_tap", tap)))
    }

    @Test fun intentLockAndTheSubscribeLockStayPerSessionAfterThePairingReceipt() {
        val g = gate()
        readInSession(g, "s1")
        g.noteSessionPairing("s2", p1)
        // the fresh session still has to state intent itself
        assertEquals("intent", lock(g.check("s2", "a11y_tap", tap)))
        assertSame(McpActionGate.Decision.Allow, g.check("s2", "wkappbot_cli", cli("skill", "search", "tap", "the", "button")))
        assertTrue(g.recordSearch("s2", 3))
        assertSame(McpActionGate.Decision.Allow, g.check("s2", "a11y_tap", tap))
        // another fresh session of the pairing is again stopped by intent-lock only
        g.noteSessionPairing("s3", p1)
        assertEquals("intent", lock(g.check("s3", "a11y_tap", tap)))
    }

    @Test fun aGatewayReceiptForAGatedSessionRecordsForItsPairing() {
        val g = gate()
        val session = "1".repeat(32)
        g.noteSessionPairing(session, p1)
        val frame = JSONObject().put("type", "gate_receipt").put("session", session).put("kind", "read")
            .put("skill", "on-load").put("hash", h1).put("list_version", "v1")
        assertTrue(GateReceipts.apply(g, frame))
        g.noteSessionPairing("s2", p1)
        assertEquals("intent", lock(g.check("s2", "a11y_tap", tap)))
    }

    private class PairingSwitchStore(override var enabled: Boolean = false) : SkillsLockPairingStore

    @Test fun anMcpToolCannotTurnThePairingSwitchOnOnlyTheOwnerSettingsScreenCan() {
        val store = PairingSwitchStore()
        val sw = SkillsLockPairingOwnerSwitch(store)
        // app_settings_set acts as MCP_TOOL: an enable attempt is refused and leaves the switch off.
        for (actor in listOf(WkadbPolicy.SwitchActor.MCP_TOOL, WkadbPolicy.SwitchActor.INTENT)) {
            assertEquals("owner_only", sw.set(actor, true))
            assertFalse(sw.enabled)
        }
        assertEquals("owner_only", SkillsLockPairingPolicy.refusal(WkadbPolicy.SwitchActor.MCP_TOOL, true))
        assertNull(SkillsLockPairingPolicy.refusal(WkadbPolicy.SwitchActor.OWNER, true))
        // The owner's app settings card (SwitchActor.OWNER) is the only way to turn it on.
        assertNull(sw.set(WkadbPolicy.SwitchActor.OWNER, true))
        assertTrue(sw.enabled)
    }

    @Test fun aToolMayTurnThePairingSwitchOffButCanNeverTurnItBackOn() {
        val store = PairingSwitchStore(enabled = true)
        val sw = SkillsLockPairingOwnerSwitch(store)
        assertNull(sw.set(WkadbPolicy.SwitchActor.MCP_TOOL, false))
        assertFalse(sw.enabled)
        assertEquals("owner_only", sw.set(WkadbPolicy.SwitchActor.MCP_TOOL, true))
        assertFalse(sw.enabled)
        assertNull(sw.set(WkadbPolicy.SwitchActor.OWNER, false))
        assertFalse(sw.enabled)
    }

    @Test fun theOwnerSwitchDescriptorTellsToolsTheyCannotWriteIt() {
        val o = SkillsLockPairingPolicy.ownerSwitchJson()
        assertEquals(SkillsLockPairingPolicy.OPT_IN_PATH, o.getString("where"))
        assertFalse(o.getBoolean("writableByTools"))
        assertEquals("skills_lock_pairing", SkillsLockPairingPolicy.SETTING)
    }
}
