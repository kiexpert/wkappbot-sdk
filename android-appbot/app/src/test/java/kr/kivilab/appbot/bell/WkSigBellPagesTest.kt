package kr.kivilab.appbot.bell

import org.junit.Assert.*
import org.junit.Test

class WkSigBellPagesTest {
    private val envelope = WkSigBellEnvelope.seal(ByteArray(32), "phone", "claude", "task.completed",
        """{"title":"fixture","text":"synthetic"}""")
    private val kid = WkSigBellEnvelope.peekKeyId(envelope)

    private fun row(seq: Long, id: String) = """{"eventId":"$id","seq":$seq,"fromId":"claude","kind":"task.completed","kid":"$kid","d":"$envelope","acked":false}"""
    private fun page(cursor: Long, items: List<String>) =
        """{"leaseMs":45000,"registered":true,"nextCursor":$cursor,"items":[${items.joinToString(",")}]}"""

    @Test fun emptyPageDoesNotMoveCursorOrAcknowledge() {
        val p = WkSigBellPages.inbox(BellReply(200, page(10, emptyList())), 10)!!
        assertTrue(p.items.isEmpty())
        assertEquals(10L, p.nextCursor)
    }

    @Test fun authenticatedSourceIdDoesNotUseClaimedLabelAndAcknowledgmentIsSeparate() {
        val p = WkSigBellPages.inbox(BellReply(200, page(4, listOf(row(4, "id4")))), 2)!!
        assertEquals("claude", p.items.single().frame.fromId)
        assertEquals(4L, p.items.single().seq)
        assertFalse(p.items.single().alreadyAcked)
        assertEquals(45000L, p.leaseMs)
    }

    @Test fun rejectsContradictoryCursorDuplicateIdAndMismatchedEnvelopeMetadata() {
        assertNull(WkSigBellPages.inbox(BellReply(200, page(9, listOf(row(4, "id")))), 0))
        assertNull(WkSigBellPages.inbox(BellReply(200, page(5, listOf(row(4, "id"), row(5, "id")))), 0))
        val wrongKid = row(4, "id").replace(kid, "0000000000000000")
        assertNull(WkSigBellPages.inbox(BellReply(200, page(4, listOf(wrongKid))), 0))
        assertNull(WkSigBellPages.inbox(BellReply(403, page(4, listOf(row(4, "id")))), 0))
    }
}
