package kr.kivilab.appbot.bell

import java.io.StringReader
import org.junit.Assert.*
import org.junit.Test

/** JVM contract via the real stream parser, page decoder and authenticated acceptance helper. */
class WkSigBellReconnectContractTest {
    @Test fun catchesUpOneOfflineEventAndNeverDuplicatesDisplayOrAckOnHints() {
        val key = ByteArray(32)
        val event = "synthetic-offline"
        val envelope = WkSigBellEnvelope.seal(key, "dot", "claude", "task.completed",
            """{"title":"fixture","text":"offline event"}""")
        val kid = WkSigBellEnvelope.peekKeyId(envelope)
        val hints = """event: bell
data: {"v":1,"type":"inbox_hint","eventId":"$event"}

"""
        val durable = linkedMapOf<String, String>()
        val trace = mutableListOf<String>()
        var deliveryCount = 0
        var ackCount = 0
        var cursor = 0L
        var queued = false
        var currentStream = ""
        val client = WkSigBellClient { call ->
            when {
                call.method == "GET" -> {
                    assertEquals("/v1/inbox?cursor=$cursor", call.path)
                    val item = if (queued && cursor == 0L)
                        """{"seq":1,"eventId":"$event","fromId":"claude","kind":"task.completed","d":"$envelope","kid":"$kid","acked":false}"""
                        else ""
                    val next = if (item.isNotEmpty()) 1 else cursor
                    BellReply(200, """{"items":[$item],"nextCursor":$next,"registered":true,"leaseMs":45000}""")
                }
                call.method == "POST" -> {
                    assertEquals("/v1/events/$event/ack", call.path)
                    assertEquals(envelope, durable[event])
                    assertEquals(1, deliveryCount)
                    trace += "ack"
                    ackCount++
                    BellReply(200, """{"eventId":"$event","state":"acked"}""")
                }
                else -> error("Unexpected call")
            }
        }
        val inbox = WkSigBellInbox("dot", client) { supplied -> key.takeIf { supplied == kid } }
        val loop = WkSigBellReceiveLoop({ consume -> consume(StringReader(currentStream)) }, {
            val page = WkSigBellPages.inbox(client.receive(cursor), cursor)!!
            for (entry in page.items) {
                val receipt = inbox.acceptFromInbox(entry.frame) { frame ->
                    assertNull(durable.putIfAbsent(frame.eventId, frame.envelope))
                    trace += "persist"
                    deliveryCount++
                    true
                }
                assertEquals("acked", receipt.result)
            }
            cursor = page.nextCursor
        }, { 0L })

        // First connection closes before the message is queued.
        loop.runSession { true }
        assertEquals(0, deliveryCount)
        assertEquals(0, ackCount)
        queued = true
        currentStream = "id: 9999\n" + hints + hints
        loop.runSession { true }
        // Another connection, even with a repeated hint, starts at the actual inbox cursor.
        loop.runSession { true }
        assertEquals(1L, cursor)
        assertEquals(listOf("persist", "ack"), trace)
        assertEquals(1, deliveryCount)
        assertEquals(1, ackCount)
    }
}
