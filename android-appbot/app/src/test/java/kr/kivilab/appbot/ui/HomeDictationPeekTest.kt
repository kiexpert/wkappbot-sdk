package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class HomeDictationPeekTest {
    @Test fun showsLoadingOnlyWhileVisible() {
        assertEquals(HomeDictationPeek.Phase.Loading, HomeDictationPeek.initial(true).phase)
        assertEquals(HomeDictationPeek.Phase.Empty, HomeDictationPeek.initial(false).phase)
    }
    @Test fun invisibleCannotPassStoredTextToHome() {
        val v = HomeDictationPeek.resolved(false, "비공개 확정 문장")
        assertEquals(HomeDictationPeek.Phase.Empty, v.phase)
        assertNull(v.latest)
    }
    @Test fun emptyArchiveAndReadFailureAreDistinct() {
        assertEquals(HomeDictationPeek.Phase.Empty, HomeDictationPeek.resolved(true, null).phase)
        assertEquals(HomeDictationPeek.Phase.Unavailable, HomeDictationPeek.resolved(true, null, true).phase)
        assertNull(HomeDictationPeek.resolved(true, "old text", true).latest)
    }
    @Test fun showsOriginalTextFromFinalRowOnly() {
        val v = HomeDictationPeek.resolved(true, "  한국어와 API  ")
        assertEquals(HomeDictationPeek.Phase.Final, v.phase)
        assertEquals("한국어와 API", v.latest)
    }
    @Test fun previewCapDoesNotSplitSurrogatePairs() {
        val s = "가".repeat(159) + "😀글"
        val v = requireNotNull(HomeDictationPeek.resolved(true, s).latest)
        assertTrue(v.endsWith("😀…"))
        assertEquals(161, v.codePointCount(0,v.length))
    }
    @Test fun simpleProgressAndDeliveryCanBeOneLine() {
        assertTrue(useCompactNotificationLine("queued", 1.0f))
        assertTrue(useCompactNotificationLine("delivered", 1.15f))
    }
    @Test fun criticalOrUnknownStatesNeverEllipsize() {
        for (s in listOf("not_found","mailbox_full","pairing_required","permission_required","invalid_message","unknown"))
            assertFalse(useCompactNotificationLine(s, 1f))
    }
    @Test fun fontScaleAndMalformedSettingsNeverForceOneLine() {
        for (scale in listOf(1.2f, 2f, Float.NaN, Float.POSITIVE_INFINITY, 0f))
            assertFalse(useCompactNotificationLine("delivered", scale))
    }
}
