package kr.kivilab.appbot.ui

/**
 * Serialize owner opt-in on the service's main thread. Prevent a delayed stop or cleanup
 * from changing the microphone state of a later session. Only the Android service is
 * allowed to call these with an actual FGS type change; this class grants no permissions.
 */
internal class DictationForegroundGate {
    class Token internal constructor()
    enum class Phase { OFF, STARTING, ACTIVE, STOPPING }
    @Volatile private var live: Token? = null
    @Volatile var phase: Phase = Phase.OFF
        private set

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

    fun stop(token: Token, cancel: () -> Unit): Boolean {
        if (!authorized(token)) return false
        phase = Phase.STOPPING
        cancel()
        return true
    }

    /**
     * Call after actual worker resource release, not after just posting the stop. Always ends
     * at OFF with the live token cleared (a throwing or failing restore must never wedge the
     * gate in STOPPING); returns whether the MCP-only restore succeeded. Stale tokens are rejected.
     */
    fun finished(token: Token, restoreMcpOnly: () -> Boolean): Boolean {
        if (live !== token) return false
        phase = Phase.STOPPING
        val restored = try { restoreMcpOnly() } catch (_: Throwable) { false }
        live = null
        phase = Phase.OFF
        return restored
    }
}
