package kr.kivilab.appbot.bell

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class WkSigBellEnvelopeTest {
    private val key = ByteArray(32) { it.toByte() }
    private val nonce = ByteArray(12) { (0xa0 + it).toByte() }
    private val receiver = "11111111111111111111111111111111"
    private val sender = "22222222222222222222222222222222"
    private val kind = "task.completed"
    private val plain = """{"title":"빌드 완료","text":"Build 569 passed"}"""
    private val vector = "AWMNzSlmxDNmoKGio6SlpqeoqaqrnToIRDGnZ51YR2xqi5FTQlBAwJR5FM5OsCxS4wffVzvwNDKWw0ZzCGmlJLhoCfCcIzk7fITEls2bTMW1quWqzbTeNA"

    @Test fun matchesTheIndependentWorkerVectorBothWays() {
        assertEquals(vector, WkSigBellEnvelope.sealWithNonce(key, receiver, sender, kind, plain, nonce))
        assertEquals(plain, WkSigBellEnvelope.open(key, receiver, sender, kind, vector))
    }

    @Test fun rejectsMisroutingTamperingAndWrongKey() {
        fun invalid(action: () -> String) = assertThrows(WkSigBellEnvelope.InvalidEnvelope::class.java) { action() }
        invalid { WkSigBellEnvelope.open(key, "other", sender, kind, vector) }
        invalid { WkSigBellEnvelope.open(key, receiver, "other", kind, vector) }
        invalid { WkSigBellEnvelope.open(key, receiver, sender, "task.failed", vector) }
        invalid { WkSigBellEnvelope.open(ByteArray(32), receiver, sender, kind, vector) }
        val packet = Base64.getUrlDecoder().decode(vector)
        for (i in packet.indices) {
            val altered = packet.copyOf()
            altered[i] = (altered[i].toInt() xor 1).toByte()
            val wrong = Base64.getUrlEncoder().withoutPadding().encodeToString(altered)
            invalid { WkSigBellEnvelope.open(key, receiver, sender, kind, wrong) }
        }
    }

    @Test fun freshNoncesDoNotRepeatTheVectorAndNoPaddingIsAccepted() {
        val a = WkSigBellEnvelope.seal(key, receiver, sender, kind, plain)
        val b = WkSigBellEnvelope.seal(key, receiver, sender, kind, plain)
        assertNotEquals(a, b)
        assertEquals(plain, WkSigBellEnvelope.open(key, receiver, sender, kind, a))
        assertThrows(WkSigBellEnvelope.InvalidEnvelope::class.java) {
            WkSigBellEnvelope.open(key, receiver, sender, kind, b + "=")
        }
    }
}
