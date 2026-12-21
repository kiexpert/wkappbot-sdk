package kr.kivilab.appbot

import kr.kivilab.appbot.YoutubeFocusRestore.Held
import kr.kivilab.appbot.YoutubeFocusRestore.Win
import org.junit.Assert.*
import org.junit.Test

class YoutubeFocusRestoreTest {
    private val notes = Win(1, "com.notes", 0, focused = true, application = true)
    private val video = Win(2, "com.google.android.youtube", 3, focused = false, application = true)

    @Test fun capturesOwnersFocusedAppNotTheTarget() {
        assertEquals(Held("com.notes", 0), YoutubeFocusRestore.capture(listOf(notes, video), 2))
    }

    @Test fun nothingToGiveBackWhenTargetItselfHasFocus() {
        assertNull(YoutubeFocusRestore.capture(listOf(notes.copy(focused = false), video.copy(focused = true)), 2))
    }

    @Test fun restoresWhenPressStoleTheFocus() {
        val held = Held("com.notes", 0)
        assertTrue(YoutubeFocusRestore.shouldRestore(held, listOf(notes.copy(focused = false), video.copy(focused = true)), 2))
    }

    @Test fun noRestoreWhenFocusNeverMoved() {
        val held = Held("com.notes", 0)
        assertFalse(YoutubeFocusRestore.shouldRestore(held, listOf(notes, video), 2))
        assertFalse(YoutubeFocusRestore.shouldRestore(null, listOf(video.copy(focused = true)), 2))
    }

    @Test fun noRestoreWhenOwnerAlreadyGotItBack() {
        val held = Held("com.notes", 0)
        assertFalse(YoutubeFocusRestore.shouldRestore(held, listOf(notes, video.copy(focused = true)), 2))
    }
}
