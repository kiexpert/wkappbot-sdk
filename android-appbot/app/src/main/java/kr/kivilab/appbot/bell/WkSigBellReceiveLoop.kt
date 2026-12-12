package kr.kivilab.appbot.bell

import java.io.Reader

/**
 * One authenticated receive session at a time. Opening the stream first closes the
 * fetch-before-subscribe race. Inbox pagination and receipt authority stay with the
 * consumer; a hint, timer, or OS display cannot ACK.
 */
internal class WkSigBellReceiveLoop(
    private val readStream: ((Reader) -> Unit) -> Unit,
    private val catchUp: () -> Unit,
    private val monotonicMs: () -> Long,
) {
    /** One blocking pass off the Android main thread; the caller owns lifecycle and reconnect. */
    fun runSession(active: () -> Boolean) {
        if (!active()) return
        readStream { source ->
            var lastRead = 0L
            fun refresh(minGap: Long) {
                if (!active()) return
                val now = monotonicMs()
                if (minGap == 0L || now - lastRead >= minGap) {
                    catchUp()
                    lastRead = monotonicMs()
                }
            }
            refresh(0)
            val hints = WkSigBellSseHints(source)
            // No dedup buffer here: fetch from the durable cursor after every signal.
            // Duplicate hints then have no delivery effect, while retryable failures can recover.
            while (active()) {
                hints.next(active) { refresh(20_000) } ?: break
                refresh(0)
            }
        }
    }
}

/** On overload, never shorten the server's requested delay. A revoked grant must be re-enrolled. */
internal fun bellReconnectSeconds(failedAttempts: Int, last: BellTransportException?): Long? {
    if (last?.code in setOf("pairing_required", "unexpected_redirect")) return null
    return maxOf(1L shl failedAttempts.coerceIn(0, 5), last?.retryAfterSeconds?.toLong() ?: 0)
}
