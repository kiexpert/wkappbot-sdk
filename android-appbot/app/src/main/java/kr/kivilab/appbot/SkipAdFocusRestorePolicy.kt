package kr.kivilab.appbot

/**
 * Pure rules for putting the phone screen's (display 0) focus back after an automatic YouTube skip
 * press lands in a window on an external display (DeX).
 *
 * Measured on the CI emulator (runs 50506833775 / 50511575095 / 50514134667, docs/guide/mobile-qa-playbook.md):
 * on a real external display both `AccessibilityNodeInfo.ACTION_CLICK` and a display-addressed tap
 * gesture move the top focused display to that display (first seen 245 ms to ~1.2 s after the click).
 * No public accessibility flag is known to avoid that move, and wkadb/Shizuku `input -d` is neither
 * wired to a real DeX display (wkadb only ever accepts its own active virtual displays) nor measured
 * for focus on a real external display, so no focusless press is claimed here. The press goes out at
 * once and the phone's previous app is brought back to display 0 only when the focus really moved.
 *
 * No Android types: the service passes window facts in, so the same rules can move to the core.
 */
internal object SkipAdFocusRestorePolicy {
    /** First look after the press; the framework moves focus asynchronously. */
    const val CHECK_DELAY_MS = 120L
    /** Stop waiting for the move after this long (measured up to ~1.2 s on the CI emulator). */
    const val MAX_WAIT_MS = 1600L

    /** One application window as the rules see it: its display and whether it holds input focus. */
    data class Window(val displayId: Int, val packageName: String?, val label: String?, val focused: Boolean)

    /** What display 0 showed before the press: the package to bring back. */
    data class PreviousFocus(val packageName: String)

    /**
     * The app to bring back, captured right before the press. Null unless the press can move focus
     * ([targetDisplayId] > 0) and display 0 has exactly one focused application window whose package
     * is launchable and not excluded: never AppBot itself, never the skip target (YouTube was already
     * on display 0), never a sensitive (financial) app.
     */
    fun snapshot(
        windows: List<Window>,
        targetDisplayId: Int,
        ownApp: (String) -> Boolean,
        targetPackage: (String) -> Boolean,
        sensitive: (String, String?) -> Boolean,
        launchable: (String) -> Boolean
    ): PreviousFocus? {
        if (targetDisplayId <= 0) return null
        val focused = windows.filter { it.displayId == 0 && it.focused }
        // A focused window without a readable package (system dialog, keyguard-side window) makes the phone state ambiguous.
        if (focused.any { it.packageName.isNullOrBlank() }) return null
        val pkg = focused.mapNotNull { it.packageName }.distinct().singleOrNull() ?: return null
        val label = focused.firstOrNull { it.packageName == pkg }?.label
        if (ownApp(pkg) || targetPackage(pkg) || sensitive(pkg, label) || !launchable(pkg)) return null
        // The same app also open on an external display: setLaunchDisplayId(0) could pull the wrong task/window.
        if (windows.any { it.displayId > 0 && it.packageName == pkg }) return null
        return PreviousFocus(pkg)
    }

    /**
     * True only when the focus really moved to the external display holding the skip target: the
     * focused window on a display other than 0 is the target's, or no display-0 application window
     * is focused any more while the target window sits on the external display and nothing else
     * there claims focus. A press on the phone screen, a focus that stayed on display 0, or another
     * external window taking focus never counts.
     */
    fun focusMovedToExternalTarget(after: List<Window>, targetPackage: (String) -> Boolean): Boolean {
        fun isTarget(w: Window) = w.packageName?.let(targetPackage) == true
        val externalFocused = after.filter { it.displayId > 0 && it.focused }
        if (externalFocused.any(::isTarget)) return true
        if (externalFocused.isNotEmpty()) return false
        val phoneFocused = after.any { it.displayId == 0 && it.focused && !it.packageName.isNullOrBlank() }
        return !phoneFocused && after.any { it.displayId > 0 && isTarget(it) }
    }

    /** One restore attempt per press, and only when focus really moved. */
    fun shouldRestore(saved: PreviousFocus?, moved: Boolean, alreadyAttempted: Boolean): Boolean =
        saved != null && moved && !alreadyAttempted

    /** The owner moved to another app on the phone screen while waiting: leave that choice alone, never pull the old app back. */
    fun phoneAppChanged(saved: PreviousFocus, after: List<Window>): Boolean =
        after.any { it.displayId == 0 && it.focused && !it.packageName.isNullOrBlank() && it.packageName != saved.packageName }

    /** Keep looking for the asynchronous focus move until [maxWaitMs], unless it was seen or tried. */
    fun keepWaiting(
        saved: PreviousFocus?,
        moved: Boolean,
        alreadyAttempted: Boolean,
        elapsedMs: Long,
        maxWaitMs: Long = MAX_WAIT_MS
    ): Boolean = saved != null && !moved && !alreadyAttempted && elapsedMs < maxWaitMs
}
