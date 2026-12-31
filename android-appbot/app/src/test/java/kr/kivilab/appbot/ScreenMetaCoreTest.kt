package kr.kivilab.appbot

import kr.kivilab.appbot.ScreenMetaCore.WindowMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenMetaCoreTest {

    private fun win(id: Int, pkg: String?, type: String = "application", focused: Boolean = false,
                    active: Boolean = false, displayId: Int = 0, bounds: List<Int> = listOf(0, 0, 1080, 2400)) =
        WindowMeta(id, displayId, type, focused, active, pkg, bounds)

    @Test fun aFocusedAppWithTheKeyboardUpReportsBothWindows() {
        val app = win(10, "com.example.app", focused = true, active = true)
        val ime = win(11, "com.example.ime", type = "ime", bounds = listOf(0, 1500, 1080, 2400))
        val m = ScreenMetaCore.pick(listOf(win(9, "com.android.systemui", type = "other"), app, ime))
        assertEquals("com.example.app", m.focusedPackage)
        assertEquals(10, m.focusedWindowId)
        assertEquals(0, m.displayId)
        assertTrue(m.imeVisible)
        assertEquals("com.example.ime", m.imePackage)
        assertEquals(listOf(0, 1500, 1080, 2400), m.imeBounds)
    }

    @Test fun withoutTheKeyboardTheImeFieldsAreEmpty() {
        val m = ScreenMetaCore.pick(listOf(win(10, "com.example.app", focused = true)))
        assertTrue(m.imeVisible.not())
        assertNull(m.imePackage)
        assertNull(m.imeBounds)
    }

    @Test fun aFocusedApplicationWindowWinsOverAnActiveOneAndOverOtherWindows() {
        val m = ScreenMetaCore.pick(listOf(
            win(1, "com.android.systemui", type = "other", focused = true),
            win(2, "com.example.old", active = true),
            win(3, "com.example.focused", focused = true, displayId = 2),
        ))
        assertEquals("com.example.focused", m.focusedPackage)
        assertEquals(3, m.focusedWindowId)
        assertEquals(2, m.displayId)
    }

    @Test fun withoutAFocusedWindowTheActiveOneIsUsed() {
        val m = ScreenMetaCore.pick(listOf(win(4, "com.example.active", active = true, displayId = 1)))
        assertEquals("com.example.active", m.focusedPackage)
        assertEquals(4, m.focusedWindowId)
        assertEquals(1, m.displayId)
    }

    @Test fun aKeyboardWindowIsReportedEvenWhenItsPackageIsUnavailable() {
        val ime = win(7, null, type = "ime", bounds = listOf(0, 1000, 1080, 2000))
        val m = ScreenMetaCore.pick(listOf(win(5, "com.example.app", focused = true), ime))
        assertTrue(m.imeVisible)
        assertNull(m.imePackage)
        assertEquals(listOf(0, 1000, 1080, 2000), m.imeBounds)
    }

    @Test fun noWindowsMeansNothingFocusedAndNoKeyboard() {
        val m = ScreenMetaCore.pick(emptyList())
        assertNull(m.focusedPackage)
        assertNull(m.focusedWindowId)
        assertNull(m.displayId)
        assertFalse(m.imeVisible)
        assertNull(m.imePackage)
        assertNull(m.imeBounds)
    }

    @Test fun theJsonCarriesOnlyTheSixScreenMetadataFields() {
        val j = ScreenMetaCore.json(ScreenMeta("com.example.app", 10, 0, true, "com.example.ime",
            listOf(0, 1500, 1080, 2400)))
        assertEquals(setOf("focusedPackage", "focusedWindowId", "displayId", "imeVisible", "imePackage", "imeBounds"),
            j.keys().asSequence().toSet())
        val text = j.toString()
        for (forbidden in listOf("text", "suggestion", "content", "hint", "password", "editable", "token", "session"))
            assertFalse("screen metadata carries $forbidden", text.contains(forbidden))
    }

    @Test fun aBlankPackageIsNullAndLongNamesAreBounded() {
        val blank = ScreenMetaCore.pick(listOf(win(1, "   ", focused = true)))
        assertNull(blank.focusedPackage)
        val long = ScreenMetaCore.pick(listOf(win(1, "p".repeat(500), focused = true)))
        assertEquals(120, long.focusedPackage!!.length)
    }

    @Test fun malformedBoundsAreDroppedNotGuessed() {
        val ime = win(7, "com.example.ime", type = "ime", bounds = listOf(0, 1000, 1080))
        val m = ScreenMetaCore.pick(listOf(ime))
        assertTrue(m.imeVisible)
        assertNull(m.imeBounds)
    }

    private fun meta(pkg: String? = "com.example.app", win: Int? = 1, display: Int? = 0,
                     imeVisible: Boolean = false, imePkg: String? = null, imeBounds: List<Int>? = null) =
        ScreenMeta(pkg, win, display, imeVisible, imePkg, imeBounds)

    @Test fun theFirstSnapshotIsTheBaselineAndAnIdenticalOneChangesNothing() {
        val a = meta()
        assertEquals(emptyList<String>(), ScreenMetaCore.changes(null, a))
        assertEquals(emptyList<String>(), ScreenMetaCore.changes(a, a))
    }

    @Test fun aFocusChangeIsDetectedForPackageWindowOrDisplay() {
        val a = meta()
        assertEquals(listOf("focus_changed"), ScreenMetaCore.changes(a, meta(pkg = "com.other.app")))
        assertEquals(listOf("focus_changed"), ScreenMetaCore.changes(a, meta(win = 2)))
        assertEquals(listOf("focus_changed"), ScreenMetaCore.changes(a, meta(display = 1)))
    }

    @Test fun theKeyboardShowingAndHidingAreSeparateChanges() {
        val hidden = meta()
        val shown = meta(imeVisible = true, imePkg = "com.example.ime", imeBounds = listOf(0, 1500, 1080, 2400))
        assertEquals(listOf("ime_visible"), ScreenMetaCore.changes(hidden, shown))
        assertEquals(listOf("ime_hidden"), ScreenMetaCore.changes(shown, hidden))
    }

    @Test fun keyboardHeightPositionAndPackageChangesAreDetected() {
        val shown = meta(imeVisible = true, imePkg = "com.example.ime", imeBounds = listOf(0, 1500, 1080, 2400))
        assertEquals(listOf("ime_bounds_changed"),
            ScreenMetaCore.changes(shown, meta(imeVisible = true, imePkg = "com.example.ime", imeBounds = listOf(0, 1200, 1080, 2400))))
        assertEquals(listOf("ime_bounds_changed"),
            ScreenMetaCore.changes(shown, meta(imeVisible = true, imePkg = "com.example.ime", imeBounds = listOf(0, 1500, 1080, 2100))))
        assertEquals(listOf("ime_package_changed"),
            ScreenMetaCore.changes(shown, meta(imeVisible = true, imePkg = "com.other.ime", imeBounds = listOf(0, 1500, 1080, 2400))))
        assertEquals(listOf("ime_package_changed", "ime_bounds_changed"),
            ScreenMetaCore.changes(shown, meta(imeVisible = true, imePkg = "com.other.ime", imeBounds = listOf(0, 1400, 1080, 2300))))
    }

    @Test fun theHistoryRecordsTheLastChangeCountAndTime() {
        val history = ScreenMetaHistory()
        val shown = meta(imeVisible = true, imePkg = "com.example.ime", imeBounds = listOf(0, 1500, 1080, 2400))
        assertEquals(emptyList<String>(), history.record(meta(), 1000L))
        val first = history.describe(shown, 2000L)
        assertEquals(1, first.getInt("count"))
        assertEquals(listOf("ime_visible"), (0 until first.getJSONArray("lastKinds").length()).map { first.getJSONArray("lastKinds").getString(it) })
        assertEquals(2000L, first.getLong("lastAtElapsedMs"))
        // An unchanged read keeps the last change summary.
        val same = history.describe(shown, 3000L)
        assertEquals(1, same.getInt("count"))
        assertEquals(2000L, same.getLong("lastAtElapsedMs"))
        // A bounds change is counted and moves the time.
        val resized = meta(imeVisible = true, imePkg = "com.example.ime", imeBounds = listOf(0, 1200, 1080, 2400))
        val second = history.describe(resized, 4000L)
        assertEquals(2, second.getInt("count"))
        assertEquals(listOf("ime_bounds_changed"), (0 until second.getJSONArray("lastKinds").length()).map { second.getJSONArray("lastKinds").getString(it) })
        assertEquals(4000L, second.getLong("lastAtElapsedMs"))
        // Focus change and keyboard hide in one snapshot are both reported.
        val hidden = history.describe(meta(pkg = "com.other.app"), 5000L)
        assertEquals(3, hidden.getInt("count"))
        val kinds = (0 until hidden.getJSONArray("lastKinds").length()).map { hidden.getJSONArray("lastKinds").getString(it) }
        assertEquals(listOf("focus_changed", "ime_hidden"), kinds)
    }

    @Test fun aFreshHistoryHasNoChangeYet() {
        val d = ScreenMetaHistory().describe(meta(), 10L)
        assertEquals(0, d.getInt("count"))
        assertEquals(0, d.getJSONArray("lastKinds").length())
        assertTrue(d.isNull("lastAtElapsedMs"))
    }

    @Test fun aBurstOfWindowEventsGetsOneLeadingReadAndOneTrailingReadAfterTheLastEvent() {
        val c = ScreenMetaCoalescer(200L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(1_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(1_010L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(200L), c.onEvent(1_050L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(200L), c.onEvent(1_120L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(80L), c.onTrailingDue(1_240L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onTrailingDue(1_320L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(1_330L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onTrailingDue(1_600L))
    }

    @Test fun anEventWhileAReadIsRunningIsNotDroppedAndGetsItsTrailingRead() {
        val c = ScreenMetaCoalescer(200L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(2_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onEvent(2_030L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(170L), c.onReadDone(2_060L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onTrailingDue(2_230L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(2_240L))
    }

    @Test fun anEventAfterTheWindowPassedIsReadAtOnce() {
        val c = ScreenMetaCoalescer(200L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(3_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(3_010L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(3_210L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(3_220L))
    }

    @Test fun anEventDuringASlowReadThatPassedTheWindowGetsAnImmediateTrailingRead() {
        val c = ScreenMetaCoalescer(200L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(4_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onEvent(4_050L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onReadDone(4_300L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(4_310L))
    }

    @Test fun repeatedEventsInsideTheWindowStillGetReads() {
        val c = ScreenMetaCoalescer(200L, 1_000L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(5_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(5_010L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(200L), c.onEvent(5_100L))
        // 200 ms after the last read the next event is read at once: a stream of events cannot starve the snapshot
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(5_200L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(5_210L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(200L), c.onEvent(5_300L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(200L), c.onTrailingDue(5_300L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onTrailingDue(5_500L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(5_510L))
    }

    @Test fun maxWaitCapsTheTrailingWaitWhenTheQuietWindowIsLonger() {
        val c = ScreenMetaCoalescer(1_000L, 300L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(1_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(1_010L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(100L), c.onEvent(1_200L)) // min(1200+1000, 1000+300) = 1300
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(50L), c.onEvent(1_250L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onTrailingDue(1_300L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(1_310L))
    }

    @Test fun resetForgetsTheBurstSoTheNextEventReadsAtOnce() {
        val c = ScreenMetaCoalescer(200L)
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(7_000L))
        assertEquals(ScreenMetaCoalescer.Action.None, c.onReadDone(7_010L))
        assertEquals(ScreenMetaCoalescer.Action.ReadAfter(200L), c.onEvent(7_050L))
        c.reset()
        assertEquals(ScreenMetaCoalescer.Action.None, c.onTrailingDue(7_250L))
        assertEquals(ScreenMetaCoalescer.Action.ReadNow, c.onEvent(7_060L))
    }
}
