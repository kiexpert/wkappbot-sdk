package kr.kivilab.appbot

/** Main-thread-only first-run settings dispatch. An explicit consent callback is the only arm. */
internal class FirstSetupAttempt {
    private var pending = false
    private var resumed = false
    val ready: Boolean get() = pending && resumed

    fun accept(alreadyOpened: Boolean) {
        pending = !alreadyOpened
    }

    fun resume() { resumed = true }
    fun pause() { resumed = false }
    fun cancel() { pending = false }

    /** Consume before dispatch, even on failure; never retry an unsolicited settings launch. */
    fun dispatch(eligible: Boolean, focused: Boolean, launch: () -> Boolean): Boolean {
        if (!eligible) {
            cancel()
            return false
        }
        if (!ready || !focused) return false
        cancel()
        return launch()
    }
}
