package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Only non-secret facts go into the status decision. It never starts the owner's login prompt or contacts GitHub;
 * a renewal that is due is done by OwnerGitWorkspace before this decision runs.
 */
internal object OwnerGitLoginStatus {
    enum class Credential { NONE, PAT, APP_USER, UNKNOWN }
    enum class Local(val wire: String) {
        NONE("not_enrolled"),
        ENROLLED("credential_enrolled"),
        EXPIRED("credential_expired"),
        RENEW_PENDING("credential_renew_pending"),
        INVALID("invalid_local_enrollment"),
        APP_MISMATCH("github_app_enrollment_mismatch"),
        STORE_UNAVAILABLE("enrollment_store_unavailable")
    }

    fun evaluate(
        storeAvailable: Boolean,
        bindingValid: Boolean,
        credential: Credential,
        appMatches: Boolean,
        issued: Long,
        expires: Long,
        now: Long,
        renewPending: Boolean = false,
    ): Local {
        if (!storeAvailable) return Local.STORE_UNAVAILABLE
        if (credential == Credential.NONE) return Local.NONE
        if (!bindingValid || credential == Credential.UNKNOWN) return Local.INVALID
        if (credential == Credential.PAT) return Local.ENROLLED
        if (!appMatches) return Local.APP_MISMATCH
        if (issued <= 0 || expires <= issued || now < issued ||
            expires != GitHubOwnerAuth.NEVER && expires - issued > 28_800_000L) return Local.INVALID
        if (now < expires) return Local.ENROLLED
        return if (renewPending) Local.RENEW_PENDING else Local.EXPIRED
    }

    /** How long the saved app sign-in lasts, for `git status`: an AI must not ask the owner for one that ends. */
    fun lasting(expires: Long, renewable: Boolean): String = when {
        expires == GitHubOwnerAuth.NEVER -> "never_expires"
        renewable -> "renews_itself"
        else -> "ends_within_8_hours"
    }

    /** Lead time before expiry at which a saved sign-in with a refresh token is renewed: fewer than ten minutes left, or already lapsed. */
    const val RENEW_BEFORE_MS = 10 * 60 * 1_000L

    fun renewDue(expires: Long, now: Long): Boolean = expires - now < RENEW_BEFORE_MS

    /** The renewal state `git status` prints: [MISSING] when no refresh token is saved, [READY] when one waits for its due time, [NOT_NEEDED] when the sign-in never expires. */
    enum class Refresh(val wire: String) {
        MISSING("missing"), READY("ready"), RENEWED("renewed"), PENDING("pending"), REFUSED("refused"), NOT_NEEDED("not_needed")
    }

    /** Why the owner's sign-in is needed now, as a fixed code; null when no owner sign-in is needed. */
    fun signInReason(local: Local, hasRefresh: Boolean, refresh: Refresh): String? = when (local) {
        Local.ENROLLED -> null
        Local.NONE -> "not_signed_in"
        Local.RENEW_PENDING -> "renew_pending"
        Local.INVALID -> Local.INVALID.wire
        Local.APP_MISMATCH -> Local.APP_MISMATCH.wire
        Local.STORE_UNAVAILABLE -> Local.STORE_UNAVAILABLE.wire
        Local.EXPIRED -> when {
            refresh == Refresh.REFUSED -> "refresh_refused"
            refresh == Refresh.PENDING -> "renew_pending"
            !hasRefresh -> "refresh_missing"
            else -> "expired"
        }
    }

    /**
     * The non-secret facts `git status` adds for a saved app sign-in: how long it lasts, whether a refresh token is
     * saved, what the last renewal check did and when the last renewal succeeded. Never a token, code or account name.
     */
    fun facts(credential: Credential, hasRefresh: Boolean, expires: Long, refreshExpires: Long,
              renewedAt: Long, refresh: Refresh): JSONObject = JSONObject().apply {
        if (credential != Credential.APP_USER) return@apply
        // A sign-in without an end (GitHub named no expiry) needs no refresh token: saying "missing" beside
        // "never_expires" read as a sign-in about to expire (measured 2027-01-02 on 7.14.1004.2303).
        val endless = expires == GitHubOwnerAuth.NEVER
        put("signInLasts", lasting(expires, hasRefresh))
        put("hasRefreshToken", hasRefresh)
        put("refreshState", if (endless) Refresh.NOT_NEEDED.wire else refresh.wire)
        if (endless) put("refreshNote", "this sign-in never expires, so no refresh token is needed")
        if (expires > 0 && expires != GitHubOwnerAuth.NEVER) put("expiresAt", expires)
        if (hasRefresh && refreshExpires > 0) put("refreshExpiresAt", refreshExpires)
        if (renewedAt > 0) put("lastRenewedAt", renewedAt)
    }

    /** The three-word precheck state for core_status: enrolled, expired or none (a pending renewal reads as expired). */
    fun precheckState(local: Local): String = when (local) {
        Local.ENROLLED -> "enrolled"
        Local.EXPIRED, Local.RENEW_PENDING -> "expired"
        else -> "none"
    }
}
