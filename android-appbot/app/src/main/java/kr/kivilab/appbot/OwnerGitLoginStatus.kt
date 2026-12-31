package kr.kivilab.appbot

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
}
