package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives [ImeTextCommit] against a fake editor that really holds a composing region, so the tests
 * compare the final editor text rather than only the call order.
 */
class ImeTextCommitTest {
    private class FakeEditor {
        var text = ""            // text before the composing region
        var composing: String? = null
        val calls = mutableListOf<String>()
        var batchAccepted = true
        var rejectCommit = false

        fun displayed() = text + (composing ?: "")

        fun beginBatchEdit(): Boolean { calls += "beginBatchEdit"; return batchAccepted }
        fun endBatchEdit() { calls += "endBatchEdit" }
        fun finishComposingText() {
            calls += "finishComposingText"
            composing?.let { text += it }
            composing = null
        }
        fun setComposingText(value: String, cursor: Int): Boolean {
            check(cursor == 1)
            calls += "setComposingText($value,$cursor)"
            composing = value.ifEmpty { null }
            return true
        }
        fun commitText(value: String, cursor: Int): Boolean {
            check(cursor == 1)
            calls += "commitText($value,$cursor)"
            if (rejectCommit) return false
            text += value        // commitText replaces the composing region
            composing = null
            return true
        }
        /** A composing region created by another keyboard, not by this tool. */
        fun foreignComposing(value: String) { composing = value }

        fun type(owner: ImeTextCommit, value: String, compose: Boolean): Boolean =
            if (compose) owner.compose(value, ::setComposingText)
            else owner.commit(value, ::beginBatchEdit, ::endBatchEdit, ::finishComposingText, ::commitText)
        fun caption(owner: ImeTextCommit, value: String): Boolean =
            owner.insertCaption(value, ::beginBatchEdit, ::endBatchEdit, ::finishComposingText, ::commitText)
    }

    @Test fun toolComposingThenCommitReplacesItInPlace() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "하", compose = true))
        assertTrue(editor.type(owner, "한", compose = true))
        assertTrue(editor.type(owner, "한글", compose = false))
        assertEquals("한글", editor.displayed())
        assertNull(editor.composing)
        assertEquals(
            listOf(
                "setComposingText(하,1)", "setComposingText(한,1)", "commitText(한글,1)",
            ),
            editor.calls,
        )
    }

    @Test fun foreignComposingIsFinishedBeforeTheNewText() {
        val editor = FakeEditor().apply { foreignComposing("안녕") }
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "와", compose = false))
        assertEquals("안녕와", editor.displayed())
        assertEquals(
            listOf("beginBatchEdit", "finishComposingText", "commitText(와,1)", "endBatchEdit"),
            editor.calls,
        )
    }

    @Test fun captionFollowsForeignComposingWord() {
        val editor = FakeEditor().apply { foreignComposing("안녕") }
        val owner = ImeTextCommit()
        assertTrue(editor.caption(owner, "다음 정류장은 City Hall입니다."))
        assertEquals("안녕다음 정류장은 City Hall입니다.", editor.displayed())
        assertEquals(
            listOf(
                "beginBatchEdit", "finishComposingText",
                "commitText(다음 정류장은 City Hall입니다.,1)", "endBatchEdit",
            ),
            editor.calls,
        )
    }

    @Test fun captionAfterToolComposingKeepsTheWordThenAppendsTheCaption() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "한", compose = true))
        assertTrue(editor.caption(owner, "다음 정류장"))
        assertEquals("한다음 정류장", editor.displayed())
        assertEquals(
            listOf(
                "setComposingText(한,1)", "beginBatchEdit", "finishComposingText",
                "commitText(다음 정류장,1)", "endBatchEdit",
            ),
            editor.calls,
        )
    }

    @Test fun toolComposingThenEmptyCommitCancelsIt() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "한", compose = true))
        assertTrue(editor.type(owner, "", compose = false))
        assertEquals("", editor.displayed())
        assertNull(editor.composing)
        assertEquals(listOf("setComposingText(한,1)", "commitText(,1)"), editor.calls)
    }

    @Test fun foreignComposingWithEmptyCommitKeepsMainBehavior() {
        val editor = FakeEditor().apply { foreignComposing("안녕") }
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "", compose = false))
        assertEquals("", editor.displayed())
        assertEquals(listOf("commitText(,1)"), editor.calls)
    }

    @Test fun emptyCaptionNeverEndsComposingOrCommits() {
        val editor = FakeEditor().apply { foreignComposing("안녕") }
        val owner = ImeTextCommit()
        assertFalse(editor.caption(owner, ""))
        assertEquals("안녕", editor.displayed())
        assertTrue(editor.calls.isEmpty())
    }

    @Test fun ownershipEndsAfterCommit() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "한", compose = true))
        assertTrue(editor.type(owner, "한글", compose = false))
        editor.foreignComposing("안녕")
        assertTrue(editor.type(owner, "와", compose = false))
        assertEquals("한글안녕와", editor.displayed())
    }

    @Test fun ownershipEndsAfterCaption() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "한", compose = true))
        assertTrue(editor.caption(owner, "정류장"))
        editor.foreignComposing("안녕")
        assertTrue(editor.type(owner, "와", compose = false))
        assertEquals("한정류장안녕와", editor.displayed())
    }

    @Test fun ownershipEndsAfterClear() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "한", compose = true))
        owner.clear()   // finishComposing, sendKey, deleteBefore or editor replacement
        assertTrue(editor.type(owner, "한글", compose = false))
        assertEquals("한한글", editor.displayed())
        assertEquals(
            listOf(
                "setComposingText(한,1)", "beginBatchEdit", "finishComposingText",
                "commitText(한글,1)", "endBatchEdit",
            ),
            editor.calls,
        )
    }

    @Test fun emptyComposeEndsOwnership() {
        val editor = FakeEditor()
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "한", compose = true))
        assertTrue(editor.type(owner, "", compose = true))
        assertEquals("", editor.displayed())
        editor.foreignComposing("안녕")
        assertTrue(editor.type(owner, "와", compose = false))
        assertEquals("안녕와", editor.displayed())
        assertTrue("finishComposingText" in editor.calls)
    }

    @Test fun insertedTextKeepsItsSpacingAndCursorPosition() {
        var committed: Pair<String, Int>? = null
        val calls = mutableListOf<String>()
        val owner = ImeTextCommit()
        assertTrue(
            owner.commit(
                "  단어 와",
                { calls += "beginBatchEdit"; true },
                { calls += "endBatchEdit" },
                { calls += "finishComposingText" },
                { value, cursor -> committed = value to cursor; true },
            )
        )
        assertEquals("  단어 와" to 1, committed)
        assertEquals(listOf("beginBatchEdit", "finishComposingText", "endBatchEdit"), calls)
    }

    @Test fun composingIsFinishedEvenWhenTheEditorRejectsTheCommit() {
        val editor = FakeEditor().apply { foreignComposing("안녕"); rejectCommit = true }
        val owner = ImeTextCommit()
        assertFalse(editor.type(owner, "와", compose = false))
        assertEquals("안녕", editor.displayed())
        assertNull(editor.composing)
        assertEquals(
            listOf("beginBatchEdit", "finishComposingText", "commitText(와,1)", "endBatchEdit"),
            editor.calls,
        )
    }

    @Test fun batchIsNotEndedWhenTheEditorRefusedIt() {
        val editor = FakeEditor().apply { foreignComposing("안녕"); batchAccepted = false }
        val owner = ImeTextCommit()
        assertTrue(editor.type(owner, "와", compose = false))
        assertEquals("안녕와", editor.displayed())
        assertEquals(
            listOf("beginBatchEdit", "finishComposingText", "commitText(와,1)"),
            editor.calls,
        )
    }

    @Test fun batchIsEndedWhenTheCommitThrows() {
        val calls = mutableListOf<String>()
        val owner = ImeTextCommit()
        var thrown = false
        try {
            owner.commit(
                "와",
                { calls += "beginBatchEdit"; true },
                { calls += "endBatchEdit" },
                { calls += "finishComposingText" },
                { _, _ -> throw IllegalStateException("editor gone") },
            )
        } catch (_: IllegalStateException) {
            thrown = true
        }
        assertTrue(thrown)
        assertEquals(listOf("beginBatchEdit", "finishComposingText", "endBatchEdit"), calls)
    }
}
