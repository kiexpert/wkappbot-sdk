package kr.kivilab.appbot

import org.json.JSONObject

/** Notification authorization is separate from a valid OAuth tool grant. */
internal object OAuthNotificationConsent {
    // The old migration stamped this value when it inferred notification consent from generic control.
    // Keep the OAuth connection usable, but never treat that marker as an explicit notification pairing.
    private const val INFERRED_TOOL_CONSENT = "oauth-consent"

    fun explicitPairingId(entry: JSONObject): String? {
        if (entry.optString("approvedBy") == INFERRED_TOOL_CONSENT) return null
        return entry.optString("pairing_id").takeIf(AiPairing::validId)
    }
}
