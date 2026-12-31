package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeTextCommitTest {
    private class Editor {
        val calls = mutableListOf<String>()
        var batchAccepted = true
        fun beginBatch(): Boolean { calls += "beginBatchEdit"; return batchAccepted }
        fun endBatch() { calls += "endBatchEdit" }
        fun finishComposing() { calls += "finishComposingText" }
        fun commit(value: String, cursor: Int): Boolean {
            calls += "commitText($value,$cursor)"
            return true
        }
        fun run(text: String): Boolean =
            ImeTextCommit.afterComposing(text, ::beginBatch, ::endBatch, ::finishComposing, ::commit)
    }

    @Test fun captionCommitEndsComposingBeforeInsertingText() {
        val editor = Editor()
        assertTrue(editor.run("다음 정류장은 City Hall입니다."))
        assertEquals(
            listOf(
                "beginBatchEdit", "finishComposingText",
                "commitText(다음 정류장은 City Hall입니다.,1)", "endBatchEdit",
            ),
            editor.calls,
        )
    }

    @Test fun insertedTextKeepsItsSpacingAndCursorPosition() {
        var committed: Pair<String, Int>? = null
        val calls = mutableListOf<String>()
        assertTrue(ImeTextCommit.afterComposing(
            "  단어 와",
            { calls += "beginBatchEdit"; true },
            { calls += "endBatchEdit" },
            { calls += "finishComposingText" },
            { value, cursor -> committed = value to cursor; true },
        ))
        assertEquals("  단어 와" to 1, committed)
        assertEquals(listOf("beginBatchEdit", "finishComposingText", "endBatchEdit"), calls)
    }

    @Test fun emptyTextNeverEndsComposingOrCommits() {
        val editor = Editor()
        assertFalse(editor.run(""))
        assertTrue(editor.calls.isEmpty())
    }

    @Test fun composingIsFinishedEvenWhenTheEditorRejectsTheCommit() {
        val editor = Editor()
        val rejected = ImeTextCommit.afterComposing(
            "와", { false }, {}, editor::finishComposing,
            { _, _ -> editor.calls += "commitText"; false },
        )
        assertFalse(rejected)
        assertEquals(
            listOf("finishComposingText", "commitText"),
            editor.calls,
        )
    }

    @Test fun batchIsNotEndedWhenTheEditorRefusedIt() {
        val editor = Editor().apply { batchAccepted = false }
        assertTrue(editor.run("와"))
        assertEquals(
            listOf("beginBatchEdit", "finishComposingText", "commitText(와,1)"),
            editor.calls,
        )
    }

    @Test fun batchIsEndedWhenTheCommitThrows() {
        val editor = Editor()
        val calls = mutableListOf<String>()
        var thrown = false
        try {
            ImeTextCommit.afterComposing(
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
        assertTrue(editor.calls.isEmpty())
    }
}
