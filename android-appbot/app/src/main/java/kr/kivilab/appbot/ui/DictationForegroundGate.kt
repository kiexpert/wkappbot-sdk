package kr.kivilab.appbot.ui

/**
 * Serialize owner opt-in on the service's main thread. Prevent a delayed stop or cleanup
 * from changing the microphone state of a later session. Only the Android service is
 * allowed to call these with an actual FGS type change; this class grants no permissions.
 */
internal class DictationForegroundGate(private val onPhase: (Phase) -> Unit = {}) {
    class Token internal constructor()
    enum class Phase { OFF, STARTING, ACTIVE, STOPPING }
    @Volatile private var live: Token? = null
    @Volatile var phase: Phase = Phase.OFF
        private set(value) {
            if (field == value) return
            field = value
            // Presentation observers must never affect authorization or resource release.
            try { onPhase(value) } catch (_: RuntimeException) {}
        }

    fun start(visible: Boolean, permission: Boolean, enableMicFgs: () -> Boolean): Token? {
        if (phase != Phase.OFF || !visible || !permission || !enableMicFgs()) return null
        return Token().also { live = it; phase = Phase.STARTING }
    }

    fun ready(token: Token): Boolean {
        if (live !== token || phase != Phase.STARTING) return false
        phase = Phase.ACTIVE
        return true
    }

    fun authorized(token: Token): Boolean = live === token &&
        (phase == Phase.STARTING || phase == Phase.ACTIVE)

    /**
     * Read queue counters only for the same current service and live capture.
     * Permission/notice and Stop can change on another thread during the read.
     * Do not hold the service/main thread or grant/extend any capture authority.
     */
    fun <T : Any> captureRead(token: Token?, noticeVisible: () -> Boolean, micGranted: () -> Boolean,
                              serviceCurrent: () -> Boolean, read: () -> T?): T? {
        if (token == null) return null
        fun eligible(): Boolean = serviceCurrent() && noticeVisible() && authorized(token) && micGranted() &&
            authorized(token) && serviceCurrent() && noticeVisible()
        if (!eligible()) return null
        val snapshot = read() ?: return null
        return snapshot.takeIf { eligible() }
    }

    fun stop(token: Token, cancel: () -> Unit): Boolean {
        if (!authorized(token)) return false
        phase = Phase.STOPPING
        cancel()
        return true
    }

    /** Call after actual worker resource release, not after just posting the stop. */
    fun finished(token: Token, restoreMcpOnly: () -> Boolean): Boolean {
        if (live !== token) return false
        phase = Phase.STOPPING
        val restored = try { restoreMcpOnly() } catch (_: RuntimeException) { false }
        if (!restored) return false
        phase = Phase.OFF
        live = null
        return true
    }
    /**
     * Retry only the service type downgrade, never microphone start or decoder work. When every attempt
     * fails the gate still ends at OFF (never stuck in STOPPING) and [onGiveUp] must drop the foreground state.
     */
    fun finishAfterWorkerRelease(
        token: Token,
        serviceCurrent: () -> Boolean,
        defer: (() -> Unit) -> Unit,
        restoreMcpOnly: () -> Boolean,
        onRestored: () -> Unit,
        onGiveUp: () -> Unit = {},
    ) {
        fun attempt(remaining: Int) {
            if (!serviceCurrent() || live !== token) return
            if (finished(token, restoreMcpOnly)) onRestored()
            else if (remaining > 1) defer { attempt(remaining - 1) }
            else {
                live = null
                phase = Phase.OFF
                onGiveUp()
            }
        }
        attempt(3)
    }
}
