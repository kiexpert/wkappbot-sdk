package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Receipts from the gateway. The gateway answers `skill search|read|list` itself (the phone may be offline), so the phone's lock never saw them; for a
 * phone-routed MCP session it now sends one frame per answered command over the device websocket, and this applies it to the gate:
 *   {"type":"gate_receipt","session":"<mcp session id>","kind":"read","skill":"<id>","hash":"<sha256>","list_version":"<v>"}
 *   {"type":"gate_receipt","session":"<mcp session id>","kind":"search","words":<n>}
 * A read counts only for the CURRENT list version with the list's own hash; anything else is ignored, so the next refusal still names what is missing.
 * Pure Kotlin (no Android types): the phone's DeviceBridge and the JVM host call the same function.
 */
object GateReceipts {
    private val SKILL = Regex("[A-Za-z0-9._-]{1,120}")
    private val HASH = Regex("[a-f0-9]{64}")
    private val OWNER = Regex("[a-f0-9]{16}")

    /** Accept delivery only for the authenticated owner of this live server-issued session. */
    fun ownsSession(ids: McpSessionIds, frame: JSONObject): Boolean {
        val owner = frame.optString("owner")
        return OWNER.matches(owner) && ids.check(owner, frame.optString("session"))
    }

    data class Delivery(val ack: JSONObject?, val refreshCatalogue: Boolean)

    /** The bridge has checked that the frame belongs to the live, authenticated session. */
    fun applyFromBridge(gate: McpActionGate, frame: JSONObject, ownerMatches: Boolean): Delivery {
        val listVersion = gate.requiredVersion()
        val accepted = ownerMatches && apply(gate, frame)
        val read = frame.optString("kind") == "read"
        val wantsVersion = frame.optString("list_version")
        val current = gate.requiredVersion()
        // The gate can accept a receipt into its pending map before any catalogue exists.
        val refresh = ownerMatches && read && wantsVersion.isNotEmpty() && wantsVersion != current
        val id = frame.optString("ack")
        if (!read || id.length != 36 ||
            !runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false)) return Delivery(null, refresh)
        val status = when {
            !accepted -> "phone_rejected"
            listVersion != wantsVersion || current != listVersion -> "pending_catalog"
            else -> "recorded"
        }
        return Delivery(JSONObject().put("type", "gate_receipt_ack").put("ack", id).put("status", status), refresh)
    }

    /** True when the frame was a well-formed receipt that the gate accepted. */
    fun apply(gate: McpActionGate, frame: JSONObject): Boolean {
        if (frame.optString("type") != "gate_receipt") return false
        val session = frame.optString("session")
        if (!McpSessionIds.isIssuedIdShape(session)) return false
        return when (frame.optString("kind")) {
            "read" -> {
                val skill = frame.optString("skill")
                val hash = frame.optString("hash")
                val version = frame.optString("list_version")
                SKILL.matches(skill) && HASH.matches(hash) && version.isNotBlank() &&
                    gate.recordRead(session, skill, hash, version)
            }
            "search" -> { val words = frame.optInt("words", -1); words in 0..64 && gate.recordSearch(session, words) }
            else -> false
        }
    }
}
