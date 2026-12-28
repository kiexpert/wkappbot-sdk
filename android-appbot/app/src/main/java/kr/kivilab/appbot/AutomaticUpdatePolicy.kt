package kr.kivilab.appbot

import kr.kivilab.appbot.ui.DictationForegroundGate

/** Pure background preparation policy. Automatic code never commits an installer session. */
internal object AutomaticUpdatePolicy {
    fun defer(automatic: Boolean, phase: DictationForegroundGate.Phase?, preparing: Boolean) =
        automatic && (preparing || (phase != null && phase != DictationForegroundGate.Phase.OFF))

    fun exactCandidate(installed: Long, published: Long, digest: String, url: String,
                       officialUrl: String, debugOverride: Boolean, force: Boolean): Boolean =
        published > 0 && (published > installed || (force && published == installed)) &&
            digest.matches(Regex("[a-f0-9]{64}")) && (debugOverride || url == officialUrl)

    /**
     * The rolling address is replaced at every publish and can keep answering with the older file for minutes, so a
     * view older than the exact request means "not there yet", never that the published build changed.
     */
    fun isBehind(seen: Long, requested: Long) = seen in 1 until requested

    /**
     * An open offer for an older build, and a newer one asked for that the stored view does not name yet: the offer is
     * kept, and the answer is to retry after the view has been read again, not that an update is already running.
     */
    fun waitsForView(offered: Long, requested: Long, published: Long) =
        offered > 0 && requested > offered && published < requested

    fun canEnter(verifying: Boolean, awaitingConfirmation: Boolean, explicitPermissionPending: Boolean) =
        !verifying && !awaitingConfirmation && !explicitPermissionPending

    /** A metadata check only reads: it may run beside an open confirmation, and must leave that confirmation alone. */
    fun canCheckMetadata(verifying: Boolean, explicitPermissionPending: Boolean) = !verifying && !explicitPermissionPending

    /** An unanswered confirmation gives way only to a newer build that the published metadata already names. */
    fun supersedes(offered: Long, requested: Long, published: Long) =
        offered > 0 && requested > offered && requested == published

    fun archiveMatches(installed: Long, published: Long, candidate: Long, force: Boolean) =
        candidate == published && (candidate > installed || (force && candidate == installed))

    fun matchesCached(version: Long, sha: String, expectedVersion: Long, expectedSha: String) =
        version > 0 && version == expectedVersion && sha.matches(Regex("[a-f0-9]{64}")) && sha == expectedSha
}

/** One attempt across UI/MCP launch and WorkManager, including an exact release token. */
internal class UpdateAttemptGate {
    private var next = 0L
    private var owner: Long? = null
    @Synchronized fun claim(): Long? {
        if (owner != null) return null
        return (++next).also { owner = it }
    }
    @Synchronized fun busy() = owner != null
    @Synchronized fun release(token: Long): Boolean {
        if (owner != token) return false
        owner = null
        return true
    }
}
