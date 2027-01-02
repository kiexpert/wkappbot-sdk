package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class SkipAdFocusRestorePolicyTest {
    private val youtube = "com.google.android.youtube"
    private val own = "kr.kivilab.appbot.debug"
    private val chrome = "com.android.chrome"
    private val bank = "com.kbstar.kbbank"

    private fun win(displayId: Int, pkg: String?, focused: Boolean = false, label: String? = null) =
        SkipAdFocusRestorePolicy.Window(displayId, pkg, label, focused)

    private fun snapshot(
        windows: List<SkipAdFocusRestorePolicy.Window>,
        targetDisplayId: Int = 3,
        ownApp: (String) -> Boolean = { it == own || it.startsWith("kr.kivilab.appbot") },
        targetPackage: (String) -> Boolean = { it == youtube || it == "com.kakao.talk" },
        sensitive: (String, String?) -> Boolean = { pkg, _ -> pkg == bank },
        launchable: (String) -> Boolean = { it != "com.no.launcher" }
    ) = SkipAdFocusRestorePolicy.snapshot(windows, targetDisplayId, ownApp, targetPackage, sensitive, launchable)

    @Test fun savesThePhoneFocusedAppBeforeAPressOnAnExternalDisplay() {
        val saved = snapshot(listOf(
            win(0, chrome, focused = true, label = "Chrome"),
            win(3, youtube, focused = false, label = "YouTube")
        ))
        assertEquals("com.android.chrome", saved?.packageName)
    }

    @Test fun nothingIsSavedForAPressOnThePhoneScreen() {
        // Measured: a press on display 0 never moves focus, so there is nothing to restore.
        assertNull(snapshot(listOf(win(0, chrome, focused = true)), targetDisplayId = 0))
        assertNull(snapshot(listOf(win(0, chrome, focused = true)), targetDisplayId = -1))
    }

    @Test fun nothingIsSavedWithoutAFocusedPhoneApp() {
        assertNull(snapshot(listOf(win(0, chrome, focused = false), win(3, youtube, focused = true))))
        assertNull(snapshot(listOf(win(0, null, focused = true), win(3, youtube, focused = true))))
    }

    @Test fun ownAppTargetAndSensitiveAppsAreNeverSaved() {
        assertNull(snapshot(listOf(win(0, own, focused = true), win(3, youtube))))
        assertNull(snapshot(listOf(win(0, "kr.kivilab.appbot", focused = true), win(3, youtube))))
        // YouTube already on the phone screen: bringing YouTube "back" would be a loop of its own.
        assertNull(snapshot(listOf(win(0, youtube, focused = true), win(3, youtube))))
        // Debug fixture runs count as the skip target too (com.kakao.talk).
        assertNull(snapshot(listOf(win(0, "com.kakao.talk", focused = true))))
        // A financial app is sensitive: never pulled to the front automatically.
        assertNull(snapshot(listOf(win(0, bank, focused = true, label = "KB국민은행"))))
    }

    @Test fun anAppWithoutALaunchIntentOrAnAmbiguousPhoneFocusIsNotSaved() {
        assertNull(snapshot(listOf(win(0, "com.no.launcher", focused = true))))
        assertNull(snapshot(listOf(win(0, chrome, focused = true), win(0, "com.android.settings", focused = true))))
        // A focused window whose package cannot be read (system dialog) makes the phone state ambiguous.
        assertNull(snapshot(listOf(win(0, chrome, focused = true), win(0, null, focused = true))))
        // Two focused windows of the same package are still one app.
        assertNotNull(snapshot(listOf(win(0, chrome, focused = true), win(0, chrome, focused = true))))
    }

    @Test fun anAppAlsoOpenOnAnExternalDisplayIsNotSaved() {
        // setLaunchDisplayId(0) on an app that also has a DeX window could bring the wrong task forward.
        assertNull(snapshot(listOf(win(0, chrome, focused = true), win(3, chrome, focused = false))))
        assertNotNull(snapshot(listOf(win(0, chrome, focused = true), win(3, "com.android.settings", focused = false))))
    }

    @Test fun theOwnerSwitchingPhoneAppsDuringTheWaitCancelsTheRestore() {
        val saved = SkipAdFocusRestorePolicy.PreviousFocus(chrome)
        assertFalse(SkipAdFocusRestorePolicy.phoneAppChanged(saved, listOf(win(0, chrome, focused = true))))
        assertFalse(SkipAdFocusRestorePolicy.phoneAppChanged(saved, listOf(win(0, chrome, focused = false))))
        assertTrue(SkipAdFocusRestorePolicy.phoneAppChanged(saved,
            listOf(win(0, "com.android.settings", focused = true), win(0, chrome, focused = false))))
    }

    @Test fun restoresOnlyWhenTheExternalTargetActuallyTookFocus() {
        val target: (String) -> Boolean = { it == youtube }
        // The external YouTube window is focused now, even if display 0 still reports its old focus.
        assertTrue(SkipAdFocusRestorePolicy.focusMovedToExternalTarget(
            listOf(win(0, chrome, focused = true), win(3, youtube, focused = true)), target))
        // Phone focus stayed on the phone: the click did not move focus (nothing to restore).
        assertFalse(SkipAdFocusRestorePolicy.focusMovedToExternalTarget(
            listOf(win(0, chrome, focused = true), win(3, youtube, focused = false)), target))
        // No display-0 window is focused and the target sits on the external display.
        assertTrue(SkipAdFocusRestorePolicy.focusMovedToExternalTarget(
            listOf(win(0, chrome, focused = false), win(3, youtube, focused = false)), target))
        // Another external app holds the focus: not the skip press's move, leave the owner's choice alone.
        assertFalse(SkipAdFocusRestorePolicy.focusMovedToExternalTarget(
            listOf(win(0, chrome, focused = false), win(3, "com.android.settings", focused = true), win(3, youtube)), target))
        // The focused external window is not the skip target.
        assertFalse(SkipAdFocusRestorePolicy.focusMovedToExternalTarget(
            listOf(win(0, chrome, focused = false), win(3, "com.android.settings", focused = true)), target))
        // Phone only.
        assertFalse(SkipAdFocusRestorePolicy.focusMovedToExternalTarget(listOf(win(0, youtube, focused = true)), target))
    }

    @Test fun aRestoreNeedsSavedFocusAMoveAndNoEarlierAttempt() {
        val saved = SkipAdFocusRestorePolicy.PreviousFocus(chrome)
        assertTrue(SkipAdFocusRestorePolicy.shouldRestore(saved, moved = true, alreadyAttempted = false))
        assertFalse(SkipAdFocusRestorePolicy.shouldRestore(null, moved = true, alreadyAttempted = false))
        assertFalse(SkipAdFocusRestorePolicy.shouldRestore(saved, moved = false, alreadyAttempted = false))
        // One attempt per press: a failed or finished restore is never repeated.
        assertFalse(SkipAdFocusRestorePolicy.shouldRestore(saved, moved = true, alreadyAttempted = true))
    }

    @Test fun theWaitForTheAsynchronousMoveIsBounded() {
        val saved = SkipAdFocusRestorePolicy.PreviousFocus(chrome)
        assertTrue(SkipAdFocusRestorePolicy.keepWaiting(saved, moved = false, alreadyAttempted = false, elapsedMs = 0))
        assertTrue(SkipAdFocusRestorePolicy.keepWaiting(saved, moved = false, alreadyAttempted = false, elapsedMs = 1200))
        assertFalse(SkipAdFocusRestorePolicy.keepWaiting(saved, moved = false, alreadyAttempted = false,
            elapsedMs = SkipAdFocusRestorePolicy.MAX_WAIT_MS))
        assertFalse(SkipAdFocusRestorePolicy.keepWaiting(saved, moved = true, alreadyAttempted = false, elapsedMs = 120))
        assertFalse(SkipAdFocusRestorePolicy.keepWaiting(saved, moved = false, alreadyAttempted = true, elapsedMs = 120))
        assertFalse(SkipAdFocusRestorePolicy.keepWaiting(null, moved = false, alreadyAttempted = false, elapsedMs = 120))
    }
}
