package kr.kivilab.appbot

/**
 * Pure rules for the bounded screen-awake lease held while an automation session has KakaoTalk open
 * on the phone's main screen (`kakao_open` fallback -> `kakao_rooms` / `kakao_read` -> restore).
 *
 * Why: while the phone sits idle during an automated read its screen timeout fires, the keyguard
 * comes up and the read answers `no_window` — observed 2027-01-01, the phone locked mid-session and
 * the chat could not be read. The lease keeps the screen on only while the session is alive:
 *  - one lease per fallback session, owned by that session's id: a stale caller (an older session's
 *    restore) can never release a newer session's lease,
 *  - every acquisition has a timeout ([LEASE_MS]) — never an untimed lock — and renewals can never
 *    extend past a hard cap measured from the session start ([MAX_SESSION_MS]),
 *  - the caller releases it at once when the session finishes (restore), fails (a read did not
 *    answer ok), is cancelled, or a new `kakao_open` replaces the session; the caller also checks
 *    on every renewal that the screen is still interactive and unlocked and KakaoTalk still holds
 *    the phone focus,
 *  - the lock is a screen-dim lock without `ACQUIRE_CAUSES_WAKEUP`: it never turns a sleeping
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

    /** [id] is the session that owns the lease, fixed for the session's whole life. */
    data class Lease(val id: Long, val sessionStartedAtMs: Long, val expiresAtMs: Long)

    /** One acquisition may ask for no less than [MIN_LEASE_MS] and never more than the session cap. */
    fun clamp(requestedMs: Long): Long = requestedMs.coerceIn(MIN_LEASE_MS, MAX_SESSION_MS)

    /**
     * A lease for session [id] that started at [sessionStartedAtMs], taken from [nowMs]: a fresh session
     * passes nowMs for both, a session whose lock was released (failed read) passes its original start.
     * Null when the hard session cap leaves no time to hold.
     */
    fun start(id: Long, sessionStartedAtMs: Long, nowMs: Long, leaseMs: Long = LEASE_MS): Lease? {
        val expiresAt = minOf(nowMs + clamp(leaseMs), sessionStartedAtMs + MAX_SESSION_MS)
        if (expiresAt <= nowMs) return null
        return Lease(id, sessionStartedAtMs, expiresAt)
    }

    /**
     * Extends [lease] for the same session and owner, never past sessionStartedAtMs + [MAX_SESSION_MS].
     * Null when the hard cap leaves no time: the caller releases at once.
     */
    fun renew(lease: Lease, nowMs: Long, leaseMs: Long = LEASE_MS): Lease? {
        val cap = lease.sessionStartedAtMs + MAX_SESSION_MS
        val expiresAt = minOf(nowMs + clamp(leaseMs), cap)
        if (expiresAt <= nowMs) return null
        return lease.copy(expiresAtMs = expiresAt)
    }

    /** How long the WakeLock may be held from [nowMs], or 0 when nothing should be held. */
    fun remainingMs(lease: Lease?, nowMs: Long): Long =
        lease?.let { (it.expiresAtMs - nowMs).coerceAtLeast(0L) } ?: 0L

    fun active(lease: Lease?, nowMs: Long): Boolean = remainingMs(lease, nowMs) > 0L

    /** True only when [lease] belongs to [sessionId]: an older session can never release a newer session's lease. */
    fun ownedBy(lease: Lease?, sessionId: Long): Boolean = lease != null && lease.id == sessionId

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
