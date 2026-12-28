package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Every way the phone refuses a gateway read receipt names itself with a fixed word. */
class GateReceiptRejectionTest {
    private var now = 1_800_000_000_000L
    private val owner = "a".repeat(16)
    private val hash = "b".repeat(64)
    private val ids = McpSessionIds({ now })
    private val gate = McpActionGate({ now }).apply { setRequired(RequiredSkills("v1", mapOf("on-load" to hash))) }
    private val session = ids.open(owner)

    private fun frame(change: JSONObject.() -> Unit = {}) = JSONObject()
        .put("type", "gate_receipt").put("kind", "read").put("session", session).put("owner", owner)
        .put("skill", "on-load").put("hash", hash).put("list_version", "v1")
        .put("ack", "00000000-0000-4000-8000-000000000000").apply(change)

    private fun reason(f: JSONObject): String? {
        val refused = GateReceipts.sessionRejection(ids, f)
        val ack = GateReceipts.applyFromBridge(gate, f, refused == null, refused).ack!!
        return if (ack.has("reason")) ack.getString("reason") else null
    }

    @Test fun acceptedReadCarriesNoReason() = assertNull(reason(frame()))
    @Test fun noOwner() = assertEquals("owner_missing", reason(frame { remove("owner") }))
    @Test fun sessionThePhoneNeverIssued() = assertEquals("session_unknown", reason(frame { put("session", "1".repeat(32)) }))
    @Test fun sessionOfAnEarlierBearer() = assertEquals("session_other_owner", reason(frame { put("owner", "c".repeat(16)) }))
    @Test fun expiredSession() {
        val f = frame()
        now += McpSessionIds.TTL_MS + 1
        assertEquals("session_expired", reason(f))
    }
    @Test fun malformedFrame() = assertEquals("bad_frame", reason(frame { put("hash", "nope") }))
    @Test fun otherSkill() = assertEquals("skill_not_required", reason(frame { put("skill", "other") }))
    @Test fun otherListVersion() = assertEquals("version_mismatch", reason(frame { put("list_version", "v2") }))
    @Test fun otherContent() = assertEquals("hash_mismatch", reason(frame { put("hash", "d".repeat(64)) }))
}
