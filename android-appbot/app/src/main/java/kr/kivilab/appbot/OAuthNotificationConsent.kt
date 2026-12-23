package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Notification authorization is separate from a valid OAuth tool grant. Fail closed: a stored grant is a mailbox identity only when it carries the
 * owner's explicit inbox choice. A pairing_id alone is not proof: it was minted on every tool consent, and the removed automatic adoption
 * (approvedBy "oauth-consent") inferred one at first use. Such grants keep their tools; the owner reconnects and chooses the inbox to receive again.
 */
internal object OAuthNotificationConsent {
    const val RECEIVE_INBOX = "receive_inbox"

    fun explicitPairingId(entry: JSONObject): String? {
        if (entry.opt(RECEIVE_INBOX) != true) return null
        return entry.optString("pairing_id").takeIf(AiPairing::validId)
    }
}
