package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** The non-UI rules of the owner's GitHub sign-in: why a saved sign-in cannot be used, how long a prompt
 *  lives, how it ended, and how the device-code poll rides out a network blip. No Android type. */

/** Why the saved sign-in cannot serve a call. Each cause names its own next step. */
internal enum class SignInCause(val code: String, val message: String) {
    NOT_SIGNED_IN("github_sign_in_required",
        "No GitHub sign-in on this phone. Run `wkappbot git login`, approve on GitHub, choose the repository, then repeat this call."),
    EXPIRED("github_sign_in_expired",
        "The GitHub sign-in on this phone expired. Run `wkappbot git login` again, then repeat this call."),
    RENEW_LATER("github_sign_in_renew_later",
        "The saved GitHub sign-in is kept while GitHub cannot be reached to renew it. Repeat this call shortly; if it keeps failing, run `wkappbot git login`."),
    CONFIG_CHANGED("github_app_config_changed",
        "This build's GitHub App settings differ from the saved sign-in. Run `wkappbot git login` again, then repeat this call."),
    OTHER_REPOSITORY("github_enrolled_for_other_repository",
        "That repository was not ticked at sign-in. It can be ticked at the next sign-in: when this sign-in expires or GitHub refuses its renewal, run `wkappbot git login`.");

    /** Only these two are answered by raising the sign-in prompt for a write. */
    val raisesPrompt get() = this == NOT_SIGNED_IN || this == EXPIRED

    fun error(enrolled: String? = null): JSONObject = JSONObject().put("error", code).put("message", message).also {
        if (this == OTHER_REPOSITORY && enrolled != null) it.put("enrolled_repository", enrolled)
    }

    /** A write's answer while the sign-in prompt waits on the phone, shaped like the consent card's. */
    fun pending(): JSONObject = JSONObject().put("ok", false).put("error", "owner_github_sign_in_pending").put("reason", code)
        .put("message", "A GitHub sign-in prompt is waiting on the phone. Ask the owner to open it, sign in and choose the repository, then repeat this call.")

    companion object {
        /** The saved facts, none of them secret except [token], which is only tested for its shape. */
        class Saved(val token: String, val repository: String?, val repositoryId: Long, val client: String?,
                    val issued: Long, val expires: Long)

        /**
         * null = usable. [target] null checks the sign-in itself; [patAllowed] is for native Git, which also takes a token the owner typed in.
         * [renewPending]: a renewal was due and GitHub could not be reached, so a lapsed token waits instead of asking the owner.
         */
        fun of(saved: Saved, config: GitHubOwnerAuth.Config, target: String?, now: Long, patAllowed: Boolean = false,
               renewPending: Boolean = false, isPat: (String) -> Boolean = { false }): SignInCause? {
            if (patAllowed && isPat(saved.token)) return null
            if (!GitHubOwnerAuth.isUserToken(saved.token)) return NOT_SIGNED_IN
            if (saved.client != config.clientId || saved.repositoryId <= 0) return CONFIG_CHANGED
            if (!GitHubOwnerAuth.isCurrent(saved.issued, saved.expires, now)) return if (renewPending) RENEW_LATER else EXPIRED
            return if (target != null && saved.repository != target) OTHER_REPOSITORY else null
        }
    }
}

/**
 * While the owner is on GitHub's sign-in page, no tool call runs: the a11y tools can act on AppBot's own windows,
 * and a caller must not press Authorize for the owner.
 */
internal object OwnerSignInPage {
    const val MAX_OPEN_MS = 15 * 60 * 1_000L
    @Volatile private var openUntil = 0L

    fun opened(now: Long) { openUntil = now + MAX_OPEN_MS }

    /** Marks the page open around [start]; a start that fails leaves no mark and returns false. */
    fun open(now: Long, start: () -> Unit): Boolean {
        opened(now)
        return runCatching(start).onFailure { closed() }.isSuccess
    }

    /** A screen read that does not go through a tool call: nothing is read while the page is open. */
    fun <T> unlessOpen(now: Long, read: () -> T): T? = if (refusal(now) == null) read() else null
    fun closed() { openUntil = 0L }

    fun refusal(now: Long): String? = if (now >= openUntil) null else
        "owner_github_sign_in_in_progress: the owner is signing in to GitHub on the phone. Repeat this call after that screen is closed."

    /** The sign-in page stays on [web]'s origin: github.com over HTTPS (a debug build may name a loopback stand-in). */
    fun allows(url: String, web: String = GitHubEndpoints.DEFAULT.web): Boolean = OwnerGitDeviceFlow.pathOn(url, web) != null
}

/** What a write is answered before any owner card, when its saved sign-in cannot work. */
internal object OwnerSignInGate {
    /**
     * null = go on to the consent card or the write. Only the paired owner connection, or a named bridge connection the
     * owner has not just denied, is answered here: no other caller learns the sign-in state or raises a prompt.
     */
    fun answer(release: Boolean, ownerGitOAuth: Boolean, mayAsk: Boolean, cause: () -> SignInCause?,
               raisePrompt: () -> Unit, enrolled: () -> String?): JSONObject? {
        if (!release || !ownerGitOAuth && !mayAsk) return null
        val found = cause() ?: return null
        if (found.raisesPrompt) {
            raisePrompt()
            return found.pending()
        }
        // The enrolled repository's name is for a connection the owner already allowed.
        return found.error(enrolled().takeIf { ownerGitOAuth }).put("ok", false)
    }
}

/** The repository list of an account read, cut to the enrolled (ticked) ids. */
internal object GitHubPinned {
    fun cut(reply: JSONObject, pinned: Set<Long>): JSONObject {
        val rows = reply.optJSONArray("repositories") ?: return reply
        val kept = JSONArray()
        for (i in 0 until rows.length()) rows.optJSONObject(i)?.takeIf { it.optLong("id") in pinned }?.let { kept.put(it) }
        if (kept.length() == rows.length()) return reply
        return JSONObject(reply.toString()).put("repositories", kept).put("returned_count", kept.length())
            .put("total_count", kept.length()).put("limited_to_allowed_repositories", true)
    }
}

/** A write GitHub refused because the installation was not granted what that write needs. */
internal object GitHubPermissionNeed {
    /** The permissions any one of which serves [verb]; empty when contents, which sign-in already requires, is enough. */
    fun of(verb: String): List<String> = when {
        verb.startsWith("rerun-") -> listOf("actions")
        verb == "issue-create" || verb == "issue-update" -> listOf("issues")
        verb == "comment" || verb == "pr-label" -> listOf("issues", "pull_requests")
        verb == "pr-merge" -> emptyList()
        verb.startsWith("pr-") || verb == "draft" || verb == "ready" -> listOf("pull_requests")
        else -> emptyList()
    }

    /** [reply] unchanged unless GitHub denied it and none of the needed permissions is granted as write. */
    fun explain(reply: JSONObject, verb: String, granted: Map<String, String>): JSONObject {
        if (reply.optString("error") != "github_access_denied") return reply
        val need = of(verb)
        if (need.isEmpty() || need.any { granted[it] == "write" }) return reply
        val named = need.joinToString(" or ") { "$it: write" }
        return JSONObject(reply.toString()).put("error", "github_permission_missing").put("permission", named)
            .put("message", "The GitHub App installation lacks $named. The owner grants it on GitHub, then repeat this call.")
    }
}

/** How the last sign-in attempt ended; `git status` prints it. */
internal enum class SignInOutcome(val wire: String) {
    CONNECTED("connected"), DECLINED("declined"), EXPIRED("code_expired"), FAILED("failed"),
    CANCELED("canceled"), NEVER_OPENED("prompt_never_opened"), NOT_STARTED("opened_not_started")
}

/** One prompt at a time: its phase, when it may lapse, and how the last one ended. */
internal class OwnerPromptLedger {
    enum class Phase(val wire: String) {
        OWNER_APPROVAL_REQUIRED("owner_approval_required"),
        GITHUB_VERIFICATION_PENDING("github_verification_pending"),
        REPOSITORY_SELECTION_REQUIRED("repository_selection_required"),
        SAVING("saving")
    }

    var current: Long? = null
        private set
    var lastOutcome: SignInOutcome? = null
        private set
    /** Why a failed attempt failed, as a fixed code. */
    var lastReason: String? = null
        private set
    private var phase = Phase.OWNER_APPROVAL_REQUIRED
    private var opened = false
    private var ended = false // this attempt already has its outcome: a later lapse must not overwrite it
    private var generation = 0L

    /** null while a prompt is already up: repeated calls never raise a second one. */
    fun raise(): Long? {
        if (current != null) return null
        phase = Phase.OWNER_APPROVAL_REQUIRED
        opened = false
        ended = false
        return (++generation).also { current = it }
    }

    fun status(): String = if (current == null) "not_enrolled" else phase.wire
    /** The owner's sign-in screen is up for the pending prompt: nothing else should be brought over it. */
    fun inProgress(): Boolean = current != null && opened
    fun opened(id: Long?) { if (id != null && id == current) opened = true }
    fun setPhase(id: Long?, next: Phase) {
        if (id == null || id != current) return
        if (next == Phase.GITHUB_VERIFICATION_PENDING) ended = false
        phase = next
    }
    fun record(id: Long?, outcome: SignInOutcome, reason: String? = null) {
        if (id == null || id != current) return
        lastReason = reason
        lastOutcome = outcome
        ended = true
    }

    /**
     * How long the prompt may still wait after a step, or null for no limit. Before a code exists it is [UNOPENED_MS];
     * once GitHub issued one it is that code's own lifetime; after the grant the open screen owns the end.
     */
    fun timeoutMs(codeLifetimeSeconds: Long? = null): Long? = when (phase) {
        Phase.OWNER_APPROVAL_REQUIRED -> UNOPENED_MS
        Phase.GITHUB_VERIFICATION_PENDING -> codeLifetimeSeconds?.let { it * 1000 + GRACE_MS } ?: UNOPENED_MS
        Phase.REPOSITORY_SELECTION_REQUIRED, Phase.SAVING -> null
    }

    /** Ends the prompt. A lapse with nothing recorded says whether the owner ever saw the screen. */
    fun end(id: Long? = null, lapsed: Boolean = false): Boolean {
        val live = current ?: return false
        if (id != null && id != live) return false
        if (lapsed && !ended) lastReason = null
        if (lapsed && !ended) lastOutcome = when {
            phase == Phase.GITHUB_VERIFICATION_PENDING -> SignInOutcome.EXPIRED
            opened -> SignInOutcome.NOT_STARTED
            else -> SignInOutcome.NEVER_OPENED
        }
        current = null
        return true
    }

    companion object {
        const val UNOPENED_MS = 5 * 60 * 1_000L
        private const val GRACE_MS = 30_000L
    }
}

/** A device-flow call that failed for a reason that may pass: no network, or GitHub answering 429 or 5xx. */
internal class GitHubUnavailable : IOException("GitHub is unavailable for the moment")

internal object GitHubDevicePoll {
    sealed interface End {
        class Granted(val session: GitHubOwnerAuth.Session, val access: GitHubOwnerAuth.Access) : End
        data object Declined : End
        data object Expired : End
        data object Canceled : End
    }

    /**
     * Polls until GitHub decides or the code's lifetime ends. An [IOException] (the browser is in front, the network
     * blinked) is retried at the same interval, also for the repository list after the grant; any other failure throws.
     */
    fun await(challenge: GitHubOwnerAuth.Challenge, poll: () -> GitHubOwnerAuth.Poll,
              repositories: (GitHubOwnerAuth.Session) -> GitHubOwnerAuth.Access,
              now: () -> Long, sleep: (Long) -> Unit, alive: () -> Boolean): End {
        val until = now() + challenge.lifetime * 1000L
        var interval = challenge.interval
        var granted: GitHubOwnerAuth.Session? = null
        while (alive()) {
            val wait = interval * 1000L
            if (now() + wait >= until) return End.Expired
            sleep(wait)
            if (!alive()) break
            if (now() >= until) return End.Expired
            try {
                val session = granted ?: when (val reply = poll()) {
                    GitHubOwnerAuth.Poll.Pending -> continue
                    GitHubOwnerAuth.Poll.SlowDown -> { interval += 5; continue }
                    GitHubOwnerAuth.Poll.Expired -> return End.Expired
                    GitHubOwnerAuth.Poll.Denied -> return End.Declined
                    is GitHubOwnerAuth.Poll.Granted -> reply.session.also { granted = it }
                }
                return End.Granted(session, repositories(session))
            } catch (_: IOException) {
                // transient: keep the code alive and ask again
            }
        }
        return End.Canceled
    }
}
