package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OAuthNotificationConsentTest {
    private fun grant() = JSONObject().put("pairing_id", AiPairing.newId())
    private fun assertNoPairing(grant: JSONObject) {
        val before = grant.toString()
        assertNull(OAuthNotificationConsent.explicitPairingId(grant))
        assertEquals(before, grant.toString())
    }

    @Test fun toolOnlyGrantDoesNotGainAPairing() = assertNoPairing(JSONObject().put("client_id", "fixture-tool-only"))
    @Test fun previouslyInferredPairingDoesNotAuthorizeNotifications() = assertNoPairing(grant().put("approvedBy", "oauth-consent"))
    @Test fun pairingIdMintedByAPlainToolConsentDoesNotAuthorizeNotifications() = assertNoPairing(grant())
    @Test fun toolsOnlyChoiceCannotUseAStoredPairingId() = assertNoPairing(grant().put(OAuthNotificationConsent.RECEIVE_INBOX, false))
    @Test fun onlyABooleanTrueIsAChoice() = assertNoPairing(grant().put(OAuthNotificationConsent.RECEIVE_INBOX, "true"))
    @Test fun inboxChoiceKeepsItsIdentifier() {
        val g = grant().put(OAuthNotificationConsent.RECEIVE_INBOX, true)
        assertEquals(g.getString("pairing_id"), OAuthNotificationConsent.explicitPairingId(g))
    }
}
