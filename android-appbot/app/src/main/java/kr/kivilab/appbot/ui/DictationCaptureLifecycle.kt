package kr.kivilab.appbot.ui

/**
 * Lifecycle for an explicitly started, local dictation session. Call on the capture worker.
 * No Android side effects: the owner must supply real permission/FGS checks and current
 * AudioRecord observations, and cancel/clear its PCM work when a route is invalidated.
 */
internal class DictationCaptureLifecycle(private val results: OfflineDictationResults) {
    class Capture internal constructor(private val session: OfflineDictationResults.Session) {
        internal fun revoke() = session.revoke()
        internal fun isAuthorized() = session.isAuthorized()
    }
    class Input internal constructor()
    enum class State { OFF, WAITING_FOR_AUDIO, LISTENING, INTERRUPTED }

    private var capture: Capture? = null
    private var session: OfflineDictationResults.Session? = null
    private var input: Input? = null
    private var route: OfflineDictationResults.Route? = null

    @Volatile var state = State.OFF
        private set

    fun start(
        explicitlyEnabled: Boolean,
        activityVisible: Boolean,
        micGranted: Boolean,
        microphoneForegroundServiceReady: Boolean,
    ): Capture? {
        if (capture != null || !explicitlyEnabled || !activityVisible || !micGranted ||
            !microphoneForegroundServiceReady) return null
        session = results.startAuthorizedSession() ?: return null
        state = State.WAITING_FOR_AUDIO
        return Capture(checkNotNull(session)).also { capture = it }
    }

    /** Not a start; only a current authorized session can replace its physical input. */
    fun attachInput(owner: Capture): Input? {
        if (capture !== owner || !owner.isAuthorized()) return null
        closeResultRoute()
        state = State.WAITING_FOR_AUDIO
        return Input().also { input = it }
    }

    fun isCurrentInput(key: Input): Boolean = input === key

    /** Positive PCM sample count plus a non-silenced, current OS audio stream is the active proof. */
    fun read(key: Input, samples: Int, silenced: Boolean): OfflineDictationResults.Route? {
        if (input !== key || capture?.isAuthorized() != true) return null
        if (silenced || samples < 0) {
            closeResultRoute()
            // A failed AudioRecord must be replaced; late callbacks cannot revive it.
            if (samples < 0) input = null
            state = State.INTERRUPTED
            return null
        }
        if (samples == 0) return null
        val current = route ?: session?.let(results::openRoute)?.also { route = it } ?: return null
        state = State.LISTENING
        return current
    }

    /** Invoked on Stop, permission revocation, or loss of the microphone FGS, not on focus changes. */
    fun stop(owner: Capture): Boolean {
        if (capture !== owner) return false
        owner.revoke()
        closeResultRoute()
        session?.let(results::stop)
        session = null
        capture = null
        input = null
        state = State.OFF
        return true
    }

    private fun closeResultRoute() {
        // Revoke before acquiring the archive lock: UI or decoder callbacks cannot
        // treat this route as current even if a previously admitted DB write is running.
        route?.let { it.revoke(); results.closeRoute(it) }
        route = null
    }
}
