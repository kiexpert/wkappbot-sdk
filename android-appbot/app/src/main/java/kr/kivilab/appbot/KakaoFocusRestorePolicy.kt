package kr.kivilab.appbot

/**
 * Pure rules for the two things `kakao_open` still owes the caller after Android answers:
 *
 * 1. **Naming the refusal.** The off-screen target is a VirtualDisplay this app creates with
 *    `PUBLIC | OWN_CONTENT_ONLY` — a normal app's display, so it is untrusted (a trusted one needs
 *    `VIRTUAL_DISPLAY_FLAG_TRUSTED` and the signature permission `ADD_TRUSTED_DISPLAY`). AOSP
 *    (`SafeActivityOptions.checkPermissions` -> `ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay`)
 *    lets an untrusted display host an activity only when the target activity is `allowEmbedded` and
 *    the caller holds `ACTIVITY_EMBEDDING` (or already has a window there); with neither, the launch
 *    throws
 *    `SecurityException: Permission Denial: starting Intent { ... } from ProcessRecord{...} (pid=..., uid=...) with launchDisplayId=<id>`.
 *    KakaoTalk's launcher activity is not allowEmbedded and this app holds neither permission, so the
 *    refusal is the normal answer on a non-root phone. The opt-in `wkadb` channel in this build is a
 *    decision path only (its Shizuku shell service is not wired, `WkadbTools`), so there is no
 *    shell-owned trusted display to route the launch to. The refusal is reported with its cause and
 *    never retried or worked around.
 *
 * 2. **Undoing the main-screen fallback.** `fallback:true` opens KakaoTalk on display 0 and takes
 *    the owner's focus. The app that held display 0 focus right before is remembered and brought
 *    back to display 0 once the next KakaoTalk read succeeds (or on `kakao_restore_focus`), with the
 *    same guards as the DeX skip restore: one attempt per fallback, never when the owner already
 *    moved to another app, not on the lock screen, never AppBot itself, KakaoTalk or a financial app.
 *
 * No Android types: callers pass window facts in, so the rules can move to the core unchanged.
 */
internal object KakaoFocusRestorePolicy {
    /** How long after a fallback open the remembered app may still be brought back. */
    const val AUTO_RESTORE_MAX_AGE_MS = 180_000L

    /** One window on any display, as the rules see it. Only focused application windows are ever looked at. */
    data class Window(val displayId: Int, val packageName: String?, val application: Boolean, val focused: Boolean)

    // ---- 1. what a failed launch means -----------------------------------------------------------------------

    enum class Failure(val wire: String) {
        /** A SecurityException whose text names launchDisplayId: Android refused the display-targeted start. */
        LAUNCH_DISPLAY_DENIED("launch_display_denied"),
        /** Another SecurityException from the same start. */
        LAUNCH_REFUSED("launch_refused"),
        /** Not a SecurityException (no display, a launch bookkeeping error, ...). */
        OTHER("other"),
    }

    data class FailureInfo(val failure: Failure, val exception: String)

    fun classify(exceptionClass: String, message: String, duringLaunch: Boolean = true): FailureInfo {
        val security = exceptionClass == "SecurityException" || exceptionClass.endsWith(".SecurityException")
        val failure = when {
            // Only the display-targeted startActivity itself can name launchDisplayId (SafeActivityOptions);
            // a SecurityException from another step of the try block is not this boundary.
            duringLaunch && security && message.contains("launchDisplayId") -> Failure.LAUNCH_DISPLAY_DENIED
            security -> Failure.LAUNCH_REFUSED
            else -> Failure.OTHER
        }
        return FailureInfo(failure, exceptionClass)
    }

    /** Why Android said no and what would satisfy it instead; null when the failure is not this boundary. */
    fun explanation(failure: Failure): String? = when (failure) {
        Failure.LAUNCH_DISPLAY_DENIED ->
            "Android refused ActivityOptions.setLaunchDisplayId onto this app's own VirtualDisplay: a normal app's " +
                "virtual display is untrusted, KakaoTalk's activity is not allowEmbedded, and this app holds neither " +
                "ACTIVITY_EMBEDDING nor INTERNAL_SYSTEM_WINDOW (AOSP SafeActivityOptions.checkPermissions -> " +
                "ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay). Only a trusted display owned by the shell " +
                "user (uid 2000, ADD_TRUSTED_DISPLAY) can host another app; the wkadb channel here is decision-only " +
                "(no Shizuku shell service is wired)."
        Failure.LAUNCH_REFUSED -> "Android refused the display-targeted launch with a SecurityException that does not name launchDisplayId."
        Failure.OTHER -> null
    }

    // ---- 2. previous phone focus -----------------------------------------------------------------------------

    /** The single application package focused on display 0, or null when none, several, or one has no readable package. */
    fun phoneFocus(windows: List<Window>): String? {
        val focused = windows.filter { it.displayId == 0 && it.application && it.focused }
        if (focused.isEmpty() || focused.any { it.packageName.isNullOrBlank() }) return null
        return focused.mapNotNull { it.packageName }.distinct().singleOrNull()
    }

    /**
     * The app to bring back, captured right before a fallback opens KakaoTalk on the main screen. Null
     * unless display 0 has one clear focused application that is launchable and is not AppBot itself,
     * KakaoTalk, or a sensitive (financial) app. The home screen counts as launchable: the caller passes
     * `launchable = { it == homePackage || getLaunchIntentForPackage(it) != null }` and brings home back
     * with `GLOBAL_ACTION_HOME` instead of a launch intent.
     */
    fun snapshot(
        windows: List<Window>,
        ownPackage: String,
        targetPackage: String,
        sensitive: (String) -> Boolean,
        launchable: (String) -> Boolean,
    ): String? {
        val front = phoneFocus(windows) ?: return null
        if (front == ownPackage || front == targetPackage) return null
        if (sensitive(front) || !launchable(front)) return null
        return front
    }

    enum class Verdict(val wire: String, val restore: Boolean) {
        RESTORE("restore", true),
        NO_PREVIOUS_FOCUS("no_previous_focus", false),
        NOTHING_TO_RESTORE("nothing_to_restore", false),
        SCREEN_LOCKED("screen_locked", false),
        TOO_OLD("too_old", false),
        NOT_LAUNCHABLE("not_launchable", false),
        FOCUS_UNREADABLE("focus_unreadable", false),
        OWNER_MOVED_ON("owner_moved_on", false),
    }

    /**
     * Whether the remembered app may be brought back now. [Verdict.RESTORE] only while KakaoTalk is
     * still the app focused on display 0: if the owner already moved on, that choice is kept.
     */
    fun verdict(
        previous: String?,
        targetPackage: String,
        windows: List<Window>,
        locked: Boolean,
        ageMs: Long,
        maxAgeMs: Long = AUTO_RESTORE_MAX_AGE_MS,
        launchable: (String) -> Boolean,
    ): Verdict = when {
        previous == null -> Verdict.NO_PREVIOUS_FOCUS
        previous == targetPackage -> Verdict.NOTHING_TO_RESTORE
        locked -> Verdict.SCREEN_LOCKED
        ageMs < 0 || ageMs > maxAgeMs -> Verdict.TOO_OLD
        !launchable(previous) -> Verdict.NOT_LAUNCHABLE
        else -> when (phoneFocus(windows)) {
            null -> Verdict.FOCUS_UNREADABLE
            targetPackage -> Verdict.RESTORE
            else -> Verdict.OWNER_MOVED_ON
        }
    }

    /**
     * A read gives the focus back only when the caller asked for it (`kakao_read {"restoreFocus":true}`)
     * and a previous app is remembered. Never on its own: two reads in a row (room list, then a chat)
     * must both reach KakaoTalk before the screen is handed back.
     */
    fun shouldRestoreAfterRead(restoreFocusRequested: Boolean, hasPrevious: Boolean): Boolean =
        restoreFocusRequested && hasPrevious
}
