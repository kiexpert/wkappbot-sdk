package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OAuthNotificationConsentTest {
    @Test fun explicitOwnerPairingKeepsItsIdentifier() {
        val id = AiPairing.newId()
        val grant = JSONObject().put("pairing_id", id)
        assertEquals(id, OAuthNotificationConsent.explicitPairingId(grant))
    }
    @Test fun toolOnlyGrantDoesNotGainAPairing() {
        val grant = JSONObject().put("client_id", "fixture-tool-only")
        val before = grant.toString()
        assertNull(OAuthNotificationConsent.explicitPairingId(grant))
        assertEquals(before, grant.toString())
    }
    @Test fun previouslyInferredPairingDoesNotAuthorizeNotifications() {
        val grant = JSONObject().put("pairing_id", AiPairing.newId()).put("approvedBy", "oauth-consent")
        val before = grant.toString()
        assertNull(OAuthNotificationConsent.explicitPairingId(grant))
        assertEquals(before, grant.toString())
    }

    @Test fun newToolsOnlyChoiceCannotUseAStoredPairingId() {
        val grant = JSONObject().put("pairing_id", AiPairing.newId())
            .put(OAuthNotificationConsent.RECEIVE_INBOX, false)
        assertNull(OAuthNotificationConsent.explicitPairingId(grant))
        org.junit.Assert.assertFalse(OAuthNotificationConsent.mayWake(grant))
    }
    @Test fun newInboxChoiceRetainsReceiveButNeverWake() {
        val id = AiPairing.newId()
        val grant = JSONObject().put("pairing_id", id)
            .put(OAuthNotificationConsent.RECEIVE_INBOX, true)
        assertEquals(id, OAuthNotificationConsent.explicitPairingId(grant))
        org.junit.Assert.assertFalse(OAuthNotificationConsent.mayWake(grant))
    }

}
