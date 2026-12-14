package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AiPairingTest {
    @Test fun legacyMigrationPreservesEveryExistingIdAndIsIdempotent() {
        val existing = AiPairing.newId()
        val migrated = AiPairing.migrateIds(listOf("", existing, "", existing))
        assertEquals(existing, migrated[1])
        assertEquals(4, migrated.toSet().size)
        assertTrue(migrated.all(AiPairing::validId))
        assertEquals(migrated, AiPairing.migrateIds(migrated) { error("no IDs should be regenerated") })
    }

    @Test fun newMailboxCanAddressTheSamePairingAfterRestart() {
        val id = AiPairing.newId()
        var box = AiMailbox()
        box.seen(id, "Claude", id)
        box.receive(id)
        assertEquals(id, box.peers().single().id)
        box = AiMailbox()
        box.seen(id, "Claude", id)
        assertEquals(id, box.peers().single().id)
        assertFalse(box.peers().single().listening)
        assertEquals("queued", box.send(null, id, "hello", "key").state)
        assertEquals("hello", box.receive(id).single().text)
    }

    @Test fun credentialRotationDisconnectsListenerButPreservesItsAddressAndQueue() {
        val id = AiPairing.newId()
        val box = AiMailbox()
        box.seen(id, "Claude", id)
        box.receive(id)
        val sent = box.send(null, id, "hello", "key")
        box.disconnect(id)
        assertEquals(id, box.peers().single().id)
        assertFalse(box.peers().single().listening)
        assertEquals(sent.id, box.receive(id).single().id)
        box.revoke(id)
        assertTrue(box.peers().isEmpty())
        assertEquals("not_found", box.status(null, sent.id!!).state)
    }
}
