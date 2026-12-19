package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.CaptionImeInsertion.Choice
import kr.kivilab.appbot.CaptionImeInsertion.Editor
import kr.kivilab.appbot.CaptionImeInsertion.EditorLease
import kr.kivilab.appbot.CaptionImeInsertion.Kind
import kr.kivilab.appbot.CaptionImeInsertion.Row
import kr.kivilab.appbot.CaptionImeInsertion.RowId

class CaptionImeInsertionTest {
    private val lease = EditorLease(1, "kr.fixture.normal", 42, Any())
    private val editor = Editor(lease, Kind.VERIFIED_NORMAL_TEXT, true, true, false, false)
    private val row = Row(RowId(7, 1), "회의에서 합의한 문장")
    private val choice = Choice(lease, row.id)

    @Test fun localChoiceCommitsOnlyExactSelectedRowOnce() {
        val received = mutableListOf<String>()
        val other = Row(RowId(8, 1), "다른 세션 문장")
        assertTrue(CaptionImeInsertion.insert(true, choice, editor, listOf(other, row)) {
            received.add(it)
        })
        assertEquals(listOf(row.finalText), received)
    }

    @Test fun noOptInOrNoChoiceNeverCallsEditor() {
        assertFalse(CaptionImeInsertion.insert(false, choice, editor, listOf(row), ::unexpected))
        assertFalse(CaptionImeInsertion.insert(true, null, editor, listOf(row), ::unexpected))
        assertFalse(CaptionImeInsertion.insert(true, choice, null, listOf(row), ::unexpected))
    }

    @Test fun protectedHiddenOrAmbiguousEditorsNeverReceiveText() {
        val blocked = listOf(
            editor.copy(kind = Kind.PASSWORD), editor.copy(kind = Kind.PIN),
            editor.copy(kind = Kind.OTP), editor.copy(kind = Kind.UNKNOWN),
            editor.copy(visible = false), editor.copy(unlocked = false),
            editor.copy(privateHint = true), editor.copy(selectionOrComposition = true),
        )
        blocked.forEach {
            assertFalse(CaptionImeInsertion.insert(true, choice, it, listOf(row), ::unexpected))
        }
    }

    @Test fun movedOrRestartedEditorNeverReceivesTextEvenWhenPackageMatches() {
        val changed = listOf(lease.copy(generation = 2), lease.copy(fieldId = 43),
            lease.copy(packageName = "kr.fixture.second"), lease.copy(connectionIdentity = Any()))
        changed.forEach {
            assertFalse(CaptionImeInsertion.insert(true, choice, editor.copy(lease = it),
                listOf(row), ::unexpected))
        }
    }

    @Test fun staleAmbiguousOrNotVisibleRowsAreNotCommitted() {
        val invalid = listOf(emptyList(), listOf(row, row), listOf(row.copy(finalText = " ")),
            List(10) { Row(RowId(7, it.toLong()), "행") })
        invalid.forEach {
            assertFalse(CaptionImeInsertion.insert(true, choice, editor, it, ::unexpected))
        }
        assertFalse(row.toString().contains(row.finalText))
    }

    @Test fun falseCommitIsNotReportedAsSuccessOrRetried() {
        var count = 0
        assertFalse(CaptionImeInsertion.insert(true, choice, editor, listOf(row)) {
            count++
            false
        })
        assertEquals(1, count)
    }

    private fun unexpected(text: String): Boolean = throw AssertionError("Unexpected commit")
}
