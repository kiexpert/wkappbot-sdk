package kr.kivilab.appbot

/**
 * Pure rules for the bounded screen-awake lease held while an automation session has KakaoTalk open
 * on the phone's main screen (`kakao_open` fallback -> `kakao_rooms` / `kakao_read` -> restore).
 *
 * Why: while the phone sits idle during an automated read its screen timeout fires, the keyguard
 * comes up and the read answers `no_window` — observed 2027-01-01, the phone locked mid-session and
 * the chat could not be read. The lease keeps the screen on only while the session is alive:
 *  - one lease per fallback session; every acquisition has a timeout (never an untimed lock),
 *  - a hard cap from the session start ([MAX_SESSION_MS]): renewals can never extend past it,
 *  - the caller releases it at once when the session finishes (restore), fails (a read did not
 *    answer ok), is cancelled, or a new `kakao_open` replaces the session,
 *  - the lock is a screen-bright lock without `ACQUIRE_CAUSES_WAKEUP`: it never turns a sleeping
 *    screen on and never touches the keyguard — an already locked phone stays locked.
 *
 * No Android types: the caller reads the clock and holds the WakeLock.
 */
internal object KakaoSessionAwakePolicy {
    /** Timeout of one acquisition; the caller renews it while the session keeps reading. */
    const val LEASE_MS = 120_000L
    /** Hard cap measured from the session start; no renewal may extend past it. */
    const val MAX_SESSION_MS = 300_000L
    const val MIN_LEASE_MS = 10_000L

    data class Lease(val sessionStartedAtMs: Long, val expiresAtMs: Long)

    /** One acquisition may ask for no less than [MIN_LEASE_MS] and never more than the session cap. */
    fun clamp(requestedMs: Long): Long = requestedMs.coerceIn(MIN_LEASE_MS, MAX_SESSION_MS)

    /**
     * A lease from [nowMs]: a fresh one when [lease] is null (session start), otherwise an extension
     * of the same session. Null when the hard session cap leaves no time to hold.
     */
    fun renew(lease: Lease?, nowMs: Long, leaseMs: Long = LEASE_MS): Lease? {
        val start = lease?.sessionStartedAtMs ?: nowMs
        val expiresAt = minOf(nowMs + clamp(leaseMs), start + MAX_SESSION_MS)
        if (expiresAt <= nowMs) return null
        return Lease(start, expiresAt)
    }

    /** How long the WakeLock may be held from [nowMs], or 0 when nothing should be held. */
    fun remainingMs(lease: Lease?, nowMs: Long): Long =
        lease?.let { (it.expiresAtMs - nowMs).coerceAtLeast(0L) } ?: 0L

    fun active(lease: Lease?, nowMs: Long): Boolean = remainingMs(lease, nowMs) > 0L

    /** Why a held lease is dropped. */
    enum class Release(val wire: String) {
        FINISHED("session_finished"),
        FAILED("read_failed"),
        REPLACED("replaced_by_open"),
        CANCELLED("cancelled"),
        EXPIRED("lease_expired"),
    }

    /**
     * The release reason that applies now, or null to keep holding: an expired lease is always
     * dropped ([Release.EXPIRED]); otherwise [asked] decides (null = the session goes on).
     */
    fun shouldRelease(lease: Lease?, nowMs: Long, asked: Release?): Release? {
        if (lease == null) return null
        if (!active(lease, nowMs)) return Release.EXPIRED
        return asked
    }
}
