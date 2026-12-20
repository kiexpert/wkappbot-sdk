package kr.kivilab.appbot

/** Only non-secret facts go into the status decision. It never starts login or contacts GitHub. */
internal object OwnerGitLoginStatus {
    enum class Credential { NONE, PAT, APP_USER, UNKNOWN }
    enum class Local(val wire: String) {
        NONE("not_enrolled"),
        ENROLLED("credential_enrolled"),
        EXPIRED("credential_expired"),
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
    ): Local {
        if (!storeAvailable) return Local.STORE_UNAVAILABLE
        if (credential == Credential.NONE) return Local.NONE
        if (!bindingValid || credential == Credential.UNKNOWN) return Local.INVALID
        if (credential == Credential.PAT) return Local.ENROLLED
        if (!appMatches) return Local.APP_MISMATCH
        if (issued <= 0 || expires <= issued || expires - issued > 28_800_000L || now < issued) return Local.INVALID
        return if (now >= expires) Local.EXPIRED else Local.ENROLLED
    }
}
