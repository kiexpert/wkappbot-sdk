package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class ClientTokenDigestTest {
    private class Store(var json: String? = null, var legacy: String? = null) : TokenStore {
        override fun read() = json
        override fun legacyToken() = legacy
        override fun write(json: String): Boolean { this.json = json; return true }
        override fun forgetLegacy() { legacy = null }
    }

    @Test fun anOldPlainTokenStillWorksAndItsTextIsGoneFromTheStore() {
        val store = Store("""[{"token":"oldplaintoken","name":"a","pairingId":"0123456789abcdef0123456789abcdef"}]""", "oldplaintoken")
        val registry = ClientRegistry(store)
        assertTrue(registry.isValid("oldplaintoken"))
        assertFalse(store.json!!.contains("oldplaintoken"))
        assertNull(store.legacy)
        assertTrue("and after a restart", ClientRegistry(store).isValid("oldplaintoken"))
        assertEquals("a", ClientRegistry(store).nameFor("oldplaintoken"))
    }

    @Test fun thePreNamedTokenIsMigratedTheSameWay() {
        val store = Store(legacy = "singletoken")
        assertTrue(ClientRegistry(store).isValid("singletoken"))
        assertFalse(store.json!!.contains("singletoken"))
        assertNull(store.legacy)
    }

    @Test fun whatIsStoredCannotBePresentedAsAToken() {
        val store = Store()
        val registry = ClientRegistry(store)
        val made = registry.add("b")
        assertTrue(registry.isValid(made.secret!!))
        assertFalse(registry.isValid(made.id))
        assertFalse(store.json!!.contains(made.secret!!))
        assertEquals(made.secret, registry.freshSecret(made.id))
        assertNull("a new process cannot show it again", ClientRegistry(store).freshSecret(made.id))
        val next = registry.rotate(made.id)!!
        assertFalse(registry.isValid(made.secret!!))
        assertTrue(registry.isValid(next.secret!!))
        registry.revoke(next.id)
        assertFalse(registry.isValid(next.secret!!))
    }
}
