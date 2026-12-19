package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OAuthAutoPairTest {
    @Test fun anAuthorizedUnpairedClientGetsAPairingRecordedAsOauthConsent() {
        val e = JSONObject().put("client_id", "c1")
        assertTrue(OAuthAutoPair.adopt(e, "ChatGPT Dot"))
        assertTrue(AiPairing.validId(e.getString("pairing_id")))
        assertEquals("oauth-consent", e.getString("approvedBy")); assertEquals("ChatGPT Dot", e.getString("oauth_client"))
        assertEquals("ChatGPT Dot", e.getString("pairing_label"))
    }
    @Test fun anAlreadyPairedEntryIsNeverChanged() {
        val e = JSONObject(); OAuthAutoPair.adopt(e, "A"); val id = e.getString("pairing_id")
        assertFalse(OAuthAutoPair.adopt(e, "B")); assertEquals(id, e.getString("pairing_id")); assertEquals("A", e.getString("oauth_client"))
    }
    @Test fun anOauthGrantedSessionReceivesWithNoPairingStep() {
        // the adopted entry yields an AiPairing, whose mailbox seat can register and collect (the receive path of PR 1025)
        val e = JSONObject(); OAuthAutoPair.adopt(e, "Dot")
        val box = AiMailbox { 0L }
        box.seen(e.getString("pairing_id"), e.getString("pairing_label"), e.getString("pairing_id"))
        box.register(e.getString("pairing_id"), "s1", "Dot")
        val to = box.peers().first { it.name.startsWith("Dot (") }.id
        box.send(null, to, "hi", "k")
        assertEquals("hi", box.collect(e.getString("pairing_id"), "s1").single().text)
    }
    @Test fun aTokenlessCallerStillCannot() {
        val box = AiMailbox { 0L }
        box.register("no-such-pairing", "s1", "x")
        assertTrue(box.peers().isEmpty()); assertTrue(box.collect("no-such-pairing", "s1").isEmpty())
    }
}
