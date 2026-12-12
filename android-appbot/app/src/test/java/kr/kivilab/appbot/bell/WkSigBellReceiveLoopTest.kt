package kr.kivilab.appbot.bell

import java.io.StringReader
import org.junit.Assert.*
import org.junit.Test

class WkSigBellReceiveLoopTest {
    @Test fun connectsBeforeFetchingAndFetchesAgainOnReconnectAndRepeatedHints() {
        val trace = mutableListOf<String>()
        val sse = """id: 999
event: bell
data: {"v":1,"type":"inbox_hint","eventId":"fixture"}

"""
        val loop = WkSigBellReceiveLoop({ use ->
            trace += "connected"
            use(StringReader(sse + sse))
        }, { trace += "inbox" }, { 0 })
        repeat(2) { loop.runSession { true } }
        assertEquals(List(2) { listOf("connected", "inbox", "inbox", "inbox") }.flatten(), trace)
    }

    @Test fun doesNotReadAfterCancellationAndKeepsRetryAfter() {
        var active = true
        var reads = 0
        val loop = WkSigBellReceiveLoop({ use -> use(StringReader(": keepalive\n\n")) }, {
            reads++
            active = false
        }, { 25_000 })
        loop.runSession { active }
        loop.runSession { active }
        assertEquals(1, reads)
        assertEquals(47L, bellReconnectSeconds(4, BellTransportException("stream_unavailable", 47)))
        assertEquals(32L, bellReconnectSeconds(100, null))
        assertNull(bellReconnectSeconds(0, BellTransportException("pairing_required")))
    }

    @Test fun refreshesInboxLeaseOnServerHeartbeatButNotDuringAnImmediateBurst() {
        var sawHeartbeat = false
        var nextTime = 0L
        val reads = mutableListOf<Long>()
        val source = object : StringReader(": keepalive\n\n: keepalive\n\n") {
            override fun read(): Int {
                if (!sawHeartbeat) { sawHeartbeat = true; nextTime = 25_000 }
                return super.read()
            }
        }
        WkSigBellReceiveLoop({ it(source) }, { reads += nextTime }, { nextTime }).runSession { true }
        assertEquals(listOf(0L, 25_000L), reads)
    }
}
