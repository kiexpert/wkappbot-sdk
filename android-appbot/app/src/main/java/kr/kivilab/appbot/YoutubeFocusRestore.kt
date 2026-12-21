package kr.kivilab.appbot

/**
 * Skip Ad presses an accessibility action inside the video's window. On a real external display the
 * platform activates that window, so the owner's input focus leaves the app they were using and never
 * comes back. We cannot press without that side effect, so we record who held the focus before the press
 * and put them back right after. Pure policy here (JVM-testable); the service does the platform calls.
 */
object YoutubeFocusRestore {

    /** The app window that held the input focus before the press. */
    data class Held(val packageName: String, val displayId: Int)

    /** One window as the policy sees it: [window] is an opaque id, [focused] its input-focus flag. */
    data class Win(val window: Int, val packageName: String?, val displayId: Int, val focused: Boolean, val application: Boolean)

    /** The focused application window that is NOT the skip target's own window, or null (nothing to give back). */
    fun capture(windows: List<Win>, targetWindow: Int): Held? =
        windows.firstOrNull { it.focused && it.application && it.window != targetWindow && !it.packageName.isNullOrEmpty() }
            ?.let { Held(it.packageName!!, it.displayId) }

    /** Restore only when the press really took the focus: the target window is now focused and the prior holder is not. */
    fun shouldRestore(held: Held?, after: List<Win>, targetWindow: Int): Boolean {
        if (held == null) return false
        val targetFocused = after.any { it.window == targetWindow && it.focused }
        val holderFocused = after.any { it.focused && it.application && it.packageName == held.packageName && it.displayId == held.displayId }
        return targetFocused && !holderFocused
    }
}
