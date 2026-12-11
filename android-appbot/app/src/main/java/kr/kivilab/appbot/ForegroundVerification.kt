package kr.kivilab.appbot

internal data class ForegroundWindow(val displayId: Int, val windowId: Int)

/** A dispatch receipt is not success. Require two consecutive observations of the same window. */
internal fun awaitVerifiedForeground(
    poll: () -> ForegroundWindow?,
    pause: () -> Unit,
    attempts: Int = 10,
): ForegroundWindow? {
    var previous: ForegroundWindow? = null
    repeat(attempts) { i ->
        val next = poll()
        if (next != null && next == previous) return next
        previous = next
        if (i + 1 < attempts) pause()
    }
    return null
}
