package kr.kivilab.appbot.bell

import java.io.IOException
import java.io.StringReader
import org.junit.Assert.*
import org.junit.Test

class WkSigBellSseHintsTest {
    private val valid = "event: bell\ndata: {\"v\":1,\"type\":\"inbox_hint\",\"eventId\":\"fixture-1\"}\n\n"

    @Test fun consumesSignalButDoesNotInterpretSseIdAsEventId() {
        val stream = WkSigBellSseHints(StringReader(": keepalive\r\n\r\nid: fake-cursor\n" + valid))
        assertEquals("fixture-1", stream.next()?.eventId)
        assertNull(stream.next())
    }

    @Test fun ignoresForeignEventFieldsAndNoPermissionFromFallback() {
        val extra = valid.replace("}", ",\"payload\":\"not a hint\"}")
        val fallback = valid.replace("inbox_hint", "fallback_due")
        val badEvent = valid.replace("event: bell", "event: other")
        val stream = WkSigBellSseHints(StringReader(extra + fallback + badEvent + valid))
        assertEquals("fixture-1", stream.next()?.eventId)
        assertNull(stream.next())
    }

    @Test fun invalidIdsAndIncompleteFramesNeverBecomeHints() {
        assertNull(WkSigBellSseHints(StringReader(valid.replace("fixture-1", "../wrong"))).next())
        assertNull(WkSigBellSseHints(StringReader(valid.removeSuffix("\n"))).next())
    }

    @Test fun oversizedLineOrFrameIsBounded() {
        assertThrows(IOException::class.java) {
            WkSigBellSseHints(StringReader(":" + "x".repeat(1024) + "\n")).next()
        }
        assertThrows(IOException::class.java) {
            WkSigBellSseHints(StringReader("data:" + "x".repeat(300) + "\ndata:" + "x".repeat(300) + "\n\n")).next()
        }
    }
}
