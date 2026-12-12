package kr.kivilab.appbot.bell

import org.junit.Assert.*
import org.junit.Test

class WkSigGrantTest {
    @Test fun storesOnlyApprovedOriginAndWellFormedGrant() {
        val key = ByteArray(32)
        assertNotNull(WkSigGrant.validated("https://wksig.example.invalid", "dot", "synthetic.token", key))
        for (bad in listOf("http://wksig.example.invalid", "https://name@wksig.example.invalid",
            "https://wksig.example.invalid/q", "https://wksig.example.invalid#secret", "https://wksig.example.invalid:444")) {
            assertNull(WkSigGrant.validated(bad, "dot", "synthetic.token", key))
        }
        assertNull(WkSigGrant.validated("https://wksig.example.invalid", "../dot", "synthetic.token", key))
        assertNull(WkSigGrant.validated("https://wksig.example.invalid", "dot", "token\nunsafe", key))
        assertNull(WkSigGrant.validated("https://wksig.example.invalid", "dot", "synthetic.token", ByteArray(31)))
    }
}
