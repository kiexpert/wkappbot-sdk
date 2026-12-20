package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class LocalCaptionPreviewTest {
    private fun started() = LocalCaptionPreview().also { assertTrue(it.start(1)) }
    private fun view(s: String, t: String) = LocalCaptionPreview.View(s, t)

    @Test fun firstIsImmediatelyVisibleButTentative() {
        assertEquals(view("", "지금 API"), started().update(1, 0, "지금 API"))
    }

    @Test fun onlyAgreedPrefixEmphasizedAndSurfacePreserved() {
        val g = started()
        g.update(1, 1, " API 지연")
        assertEquals(view(" API", "  응답"), g.update(1, 2, " API  응답"))
    }

    @Test fun compoundLatinWordNotPartiallyEmphasized() {
        val g = started()
        g.update(1, 1, "회의 mic")
        assertEquals(view("회의", " microphone"), g.update(1, 2, "회의 microphone"))
    }

    @Test fun canRetractEmphasisAndDoesNotTreatItAsFinal() {
        val g = started()
        g.update(1, 1, "API")
        assertEquals(view("API", ""), g.update(1, 2, "API"))
        assertEquals(view("", "NPU"), g.update(1, 3, "NPU"))
    }

    @Test fun duplicateOrOutOfOrderDoesNotEmphasizeOrReplace() {
        val g = started()
        g.update(1, 5, "회의")
        assertNull(g.update(1, 5, "회의"))
        assertNull(g.update(1, 4, "다른 회의"))
        assertEquals(view("", "회의"), g.current())
    }

    @Test fun continuityLossClearsAndInvalidatesItsUpdates() {
        val g = started()
        g.update(1, 1, "NPU")
        g.clear(1)
        assertNull(g.current())
        assertNull(g.update(1, 2, "NPU"))
        assertFalse(g.start(1))
        assertTrue(g.start(2))
        assertEquals(view("", "NPU"), g.update(2, 0, "NPU"))
    }

    @Test fun oldRouteCannotClearNewOne() {
        val g = started()
        assertTrue(g.start(2))
        g.update(2, 1, "두 번째")
        g.clear(1)
        assertNull(g.update(1, 20, "첫 번째"))
        assertEquals(view("", "두 번째"), g.current())
    }

    @Test fun blankOrPathologicalTextClearsAndBreaksAgreement() {
        val g = started()
        g.update(1, 1, "정상")
        assertNull(g.update(1, 2, ""))
        assertNull(g.current())
        assertEquals(view("", "정상"), g.update(1, 3, "정상"))
        assertNull(g.update(1, 4, "가".repeat(1601)))
        assertNull(g.current())
    }

    @Test fun ctrlInputIsNotRendered() {
        val g = started()
        assertNull(g.update(1, 1, "API\u0000"))
        assertEquals(view("", "API\n응답"), g.update(1, 2, "API\n응답"))
    }

    @Test fun unseenRouteCannotEmitAndTimeNeverRewinds() {
        val g = LocalCaptionPreview()
        assertNull(g.update(1, 1, "아무 내용"))
        assertFalse(g.start(-1))
        assertTrue(g.start(3))
        assertFalse(g.start(2))
        assertNull(g.update(3, -1, "아무 내용"))
    }
}
