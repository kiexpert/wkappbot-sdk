package kr.kivilab.appbot

import org.json.JSONObject

/** The pure rule of OAuth auto-pairing (see ChatGptOAuth.adoptPairing). */
object OAuthAutoPair {
    const val APPROVED_BY = "oauth-consent"

    /** Gives an unpaired, already-authorized token entry its pairing. Returns true when the entry changed. */
    fun adopt(entry: JSONObject, clientName: String?, newId: () -> String = AiPairing::newId): Boolean {
        if (AiPairing.validId(entry.optString("pairing_id"))) return false
        val name = clientName?.filter { !it.isISOControl() }?.trim()?.take(40).orEmpty()
        entry.put("pairing_id", newId()).put("approvedBy", APPROVED_BY)
        entry.put("pairing_label", name.ifEmpty { entry.optString("pairing_label").ifBlank { "연결된 AI" } })
        if (name.isNotEmpty()) entry.put("oauth_client", name)
        return true
    }
}
