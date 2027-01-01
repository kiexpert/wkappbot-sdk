package kr.kivilab.appbot

import kr.kivilab.appbot.BuildConfig

/**
 * Where this build came from. `direct` (debug/release) updates itself: a signed core OTA and an APK self-update. The `play` build type
 * (BuildConfig.PLAY, see ../PLAY.md) never updates itself: Google Play is the only update channel, the core is the one bundled in the APK.
 */
object Distribution {
    val PLAY: Boolean get() = BuildConfig.PLAY
    const val OTA_OFF_REASON = "disabled in the Google Play build: updates come via Google Play only"

    /** Tools that ACT on the phone. The play build runs ONE of them at a time and refuses batches: one explicit user-requested action per request. */
    private val ACTIONS = Regex("^(a11y_(click|tap|long_press|swipe|scroll|scroll_to|type|select|cut|paste)|global_action|wkappbot_cli|ime_(type|key|action)|app_launch|intent|browser_(click|type|open)|kakao_open|kakao_restore_focus|saf_write|saf_revoke)$")
    fun isAction(tool: String) = ACTIONS.matches(tool)
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** play build only: true when this action may start; the caller MUST call [endAction] afterwards. */
    fun beginAction(): Boolean = busy.compareAndSet(false, true)
    fun endAction() = busy.set(false)
}
