package kr.kivilab.appbot.ui

/** No authority is created here: the existing consent and foreground checks remain mandatory. */
internal object DictationStartupPolicy {
    fun mayContinue(request: Int, revision: Int, enabled: Boolean) = request == revision && enabled
    fun showStop(showStop: Boolean, off: Boolean, preparing: Boolean, enabled: Boolean, guide: Boolean) =
        showStop && (!off || preparing || (!guide && enabled))
}
