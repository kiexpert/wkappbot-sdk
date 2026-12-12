package kr.kivilab.appbot.bell

import org.json.JSONException
import org.json.JSONObject

/** Trusted metadata from an authenticated inbox response. Its message bytes remain untrusted. */
internal class BellInboxFrame(val eventId: String, val fromId: String, val kind: String, val envelope: String)

/**
 * Connects the authenticated inbox to an on-device sink. Advance the cursor in
 * the caller only after writing its replay state. A fallback/non-AI display
 * must never use acceptFromInbox; it has no receipt authority.
 */
internal class WkSigBellInbox(
    private val localPairing: String,
    private val client: WkSigBellClient,
    private val approvedKeyForKid: (String) -> ByteArray?,
) {
    class Receipt(val eventId: String, val result: String)

    /** Sink persists the encrypted frame, not plaintext, and returns true only on durable acceptance. */
    fun acceptFromInbox(frame: BellInboxFrame, persist: (authenticatedFrame: BellInboxFrame) -> Boolean): Receipt {
        if (!frame.eventId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return Receipt(frame.eventId, "invalid_event")
        val payload = try {
            val kid = WkSigBellEnvelope.peekKeyId(frame.envelope)
            val key = approvedKeyForKid(kid) ?: return Receipt(frame.eventId, "key_not_approved")
            WkSigBellEnvelope.open(key, localPairing, frame.fromId, frame.kind, frame.envelope)
        } catch (_: WkSigBellEnvelope.InvalidEnvelope) {
            return Receipt(frame.eventId, "invalid_envelope")
        }
        val validMessage = try {
            val message = JSONObject(payload)
            message.length() == 2 && message.opt("title") is String && message.opt("text") is String
        } catch (_: JSONException) { false }
        if (!validMessage) return Receipt(frame.eventId, "invalid_message")
        if (!persist(frame)) return Receipt(frame.eventId, "not_persisted")
        // A transient HTTP error keeps the same event ID eligible for an idempotent retry.
        val reply = try { client.acknowledge(frame.eventId) } catch (_: java.io.IOException) {
            return Receipt(frame.eventId, "receipt_pending")
        }
        val matchingAck = if (reply.httpStatus != 200) false else try {
            val receipt = JSONObject(reply.body)
            receipt.opt("eventId") == frame.eventId && receipt.opt("state") == "acked"
        } catch (_: JSONException) { false }
        return Receipt(frame.eventId, if (matchingAck) "acked" else "receipt_pending")
    }
}
