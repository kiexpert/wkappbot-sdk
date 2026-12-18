package kr.kivilab.appbot

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Exact owner-enrolled GitHub repository. No URL, credential or checkout path is accepted from MCP. */
internal object OwnerGitWorkspace {
    private val repositoryPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9](?:[A-Za-z0-9_-]{0,78}[A-Za-z0-9])?")
    private const val EXACT_BRANCH = "exactBranch"
    private const val LEGACY_CHECKOUT_BRANCH = "legacyCheckoutBranch"
    private val tokenPattern = Regex("github_pat_[A-Za-z0-9_]{20,240}")
    private val loaded by lazy { runCatching { System.loadLibrary("wk_git_android") }.isSuccess }
    private val lock = Any()
    private var enrollmentEpoch = 0L
    fun deviceFlowEpoch(): Long = synchronized(lock) { enrollmentEpoch }
    private var pendingSave: (() -> Access)? = null
    private var retryAfter = 0L
    private enum class Outcome { READY, REFRESH_AVAILABLE, REAUTHORIZE, RETRY }
    private class Access(val outcome: Outcome, val token: String? = null)
    private fun clearRefreshMemory() { pendingSave = null; retryAfter = 0L }
    private fun SharedPreferences.Editor.pair(session: GitHubOwnerAuth.Session) =
        putString("token", session.token).putLong("issued", session.issued).putLong("expires", session.expires)
            .putString("refresh", session.refresh).putLong("refreshExpires", session.refreshExpires)

    // Call under lock. No temporary failure erases enrollment or prompts the owner.
    private fun access(state: SharedPreferences, config: GitHubOwnerAuth.Config, rotate: Boolean): Access {
        val token = state.getString("token", null).orEmpty()
        if (state.getString("githubClient", null) != config.clientId || !GitHubOwnerAuth.isUserToken(token))
            return Access(Outcome.REAUTHORIZE)
        // SharedPreferences may show modified in-memory keys even when disk commit returned false.
        pendingSave?.let { return if (rotate) it() else Access(Outcome.RETRY) }
        val now = System.currentTimeMillis()
        val issued = state.getLong("issued", 0)
        val expires = state.getLong("expires", 0)
        val live = GitHubOwnerAuth.isCurrent(issued, expires, now)
        if (live && (!rotate || expires - now > 60_000)) return Access(Outcome.READY, token)
        val refresh = state.getString("refresh", null)
        val refreshExpires = state.getLong("refreshExpires", 0)
        if (refresh == null || now >= refreshExpires) {
            return if (live) Access(Outcome.READY, token) else Access(Outcome.REAUTHORIZE)
        }
        if (!rotate) return Access(Outcome.REFRESH_AVAILABLE)
        if (android.os.SystemClock.elapsedRealtime() < retryAfter)
            return if (live) Access(Outcome.READY, token) else Access(Outcome.RETRY)
        return when (val result = GitHubOwnerAuth(config).refresh(refresh, token)) {
            is GitHubOwnerAuth.Refresh.Rotated -> {
                persistSession(result.session) { state.edit().pair(result.session).commit() }
            }
            GitHubOwnerAuth.Refresh.Reauthorize -> Access(Outcome.REAUTHORIZE)
            GitHubOwnerAuth.Refresh.TemporaryFailure -> {
                retryAfter = android.os.SystemClock.elapsedRealtime() + 30_000L
                if (live) Access(Outcome.READY, token) else Access(Outcome.RETRY)
            }
        }
    }

    private fun persistSession(pair: GitHubOwnerAuth.Session, commit: () -> Boolean): Access {
        val retry = { finishSave(pair, commit) }
        pendingSave = retry
        return retry()
    }

    private fun finishSave(pair: GitHubOwnerAuth.Session, commit: () -> Boolean): Access {
        if (!commit()) return Access(Outcome.RETRY)
        clearRefreshMemory()
        return if (GitHubOwnerAuth.isCurrent(pair.issued, pair.expires, System.currentTimeMillis()))
            Access(Outcome.READY, pair.token) else Access(Outcome.RETRY)
    }
    private external fun nativeOperation(operation: Int, args: Array<ByteArray?>): String?

    private fun prefs(ctx: Context) = EncryptedSharedPreferences.create(ctx, "wk_owner_git_enrollment",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    fun enroll(ctx: Context, repository: String, branch: String, token: String): Boolean = synchronized(lock) {
        check(BuildConfig.OWNER_GIT_RELEASE) { "Owner Git is not enabled in this build" }
        require(repositoryPattern.matches(repository) && OwnerGitBranch.valid(branch) &&
            tokenPattern.matches(token)) { "Use owner/repo, an exact Git branch name, and a fine-grained GitHub token." }
        enrollmentEpoch++
        clearRefreshMemory()
        prefs(ctx).edit().clear().putString("repo", repository).putString("branch", branch)
            .putBoolean(EXACT_BRANCH, true).putString("token", token).putString("lease", UUID.randomUUID().toString()).commit()
    }

    val githubSignIn: GitHubOwnerAuth.Config? get() = if (BuildConfig.OWNER_GIT_RELEASE) {
        GitHubOwnerAuth.Config.parse(BuildConfig.OWNER_GITHUB_CLIENT, BuildConfig.OWNER_GITHUB_APP,
            BuildConfig.OWNER_GITHUB_INSTALLATION, BuildConfig.OWNER_GITHUB_REPOSITORIES)
    } else null

    fun rememberedGitHubRepo(ctx: Context): Long = synchronized(lock) {
        prefs(ctx).getLong("githubRepoId", 0L)
    }

    fun enrollGitHub(ctx: Context, repo: GitHubOwnerAuth.Repo, session: GitHubOwnerAuth.Session, epoch: Long): String? =
        synchronized(lock) {
            if (epoch != enrollmentEpoch) return@synchronized null
            val config = githubSignIn ?: return@synchronized null
            if (repo.id !in config.repositories || !repositoryPattern.matches(repo.fullName) ||
                !GitHubOwnerAuth.isUserToken(session.token) ||
                !GitHubOwnerAuth.isCurrent(session.issued, session.expires, System.currentTimeMillis())) return@synchronized null
            // Recheck the owner-selected immutable ID and canonical name before saving.
            if (!GitHubOwnerAuth(config).canUse(session.token, repo)) return@synchronized null
            val state = prefs(ctx)
            val sameRepo = state.getLong("githubRepoId", 0L) == repo.id &&
                state.getString("repo", null) == repo.fullName
            val oldBranch = OwnerGitBranch.stored(state.getString("branch", null), state.getBoolean(EXACT_BRANCH, false))
                ?.takeIf { sameRepo }
            val legacy = state.getString(LEGACY_CHECKOUT_BRANCH, null)?.takeIf { sameRepo }
                ?: oldBranch?.takeIf { !state.getBoolean(EXACT_BRANCH, false) }
            val branch = oldBranch ?: "owner-${UUID.randomUUID().toString().take(8)}"
            val lease = state.getString("lease", null)?.takeIf { sameRepo } ?: UUID.randomUUID().toString()
            if (!GitHubOwnerAuth.isCurrent(session.issued, session.expires, System.currentTimeMillis())) return@synchronized null
            enrollmentEpoch++
            clearRefreshMemory()
            val result = persistSession(session) {
                state.edit().clear().putString("repo", repo.fullName).putString("branch", branch)
                    .putBoolean(EXACT_BRANCH, true).putString(LEGACY_CHECKOUT_BRANCH, legacy)
                    .pair(session).putString("lease", lease)
                    .putString("githubClient", config.clientId)
                    .putLong("githubRepoId", repo.id).commit()
            }
            if (result.outcome == Outcome.READY) branch else null
        }

    fun revoke(ctx: Context): Boolean = synchronized(lock) {
        // Keep only non-secret checkout identity so a future sign-in resumes the same branch.
        enrollmentEpoch++
        clearRefreshMemory()
        prefs(ctx).edit().remove("token").remove("issued").remove("expires").remove("refresh").remove("refreshExpires").commit()
    }

    /** Uses the same exact repository binding and live installation check as native Git. */
    private fun withRepositoryCredential(ctx: Context, target: String, execute: (String) -> JSONObject): JSONObject = synchronized(lock) {
        val config = githubSignIn ?: return GitHubWriteTools.error("github_app_unavailable")
        val state = runCatching { prefs(ctx) }.getOrNull()
            ?: return GitHubWriteTools.error("github_enrollment_unavailable")
        val repo = state.getString("repo", null)
        val id = state.getLong("githubRepoId", 0)
        if (repo != target || id !in config.repositories ||
            state.getString("githubClient", null) != config.clientId)
            return GitHubWriteTools.error("github_no_matching_current_enrollment")
        // Same serialized refresh and atomic persistence as native clone/push.
        val current = access(state, config, rotate = true)
        val token = current.token ?: return GitHubWriteTools.error(
            if (current.outcome == Outcome.RETRY) "github_credential_refresh_temporary_failure"
            else "github_no_matching_current_enrollment"
        )
        if (!runCatching { GitHubOwnerAuth(config).canUse(token, GitHubOwnerAuth.Repo(id, target)) }.getOrDefault(false))
            return GitHubWriteTools.error("github_installation_not_verified")
        execute(token)
    }

    fun githubIssueDetails(ctx: Context, query: GitHubIssueDetails.Query): JSONObject = synchronized(lock) {
        val state = runCatching { prefs(ctx) }.getOrNull()
            ?: return GitHubWriteTools.error("github_enrollment_unavailable")
        val repo = state.getString("repo", null)
            ?: return GitHubWriteTools.error("github_no_matching_current_enrollment")
        if (query.repo?.equals(repo, true) == false ||
            (query.repoId != null && query.repoId != state.getLong("githubRepoId", 0)))
            return GitHubWriteTools.error("github_no_matching_current_enrollment")
        withRepositoryCredential(ctx, repo) { GitHubIssueDetails.call(query.copy(repo=repo), it, repo) }
    }

    fun githubWrite(ctx: Context, op: GitHubWriteTools.Operation): JSONObject =
        withRepositoryCredential(ctx, op.repo) { GitHubWriteTools.send(op, it) }

    fun githubCoreRead(ctx: Context, target: GitHubCoreReads.Target): JSONObject =
        withRepositoryCredential(ctx, target.repo) { GitHubCoreReads.call(target, it) }

    fun githubPrPatches(ctx: Context, query: GitHubPrPatches.Query): JSONObject =
        withRepositoryCredential(ctx, query.repo) { GitHubPrPatches.call(query, it) }

    fun githubReviewLifecycle(ctx: Context, query: GitHubReviewLifecycle.Query): JSONObject =
        withRepositoryCredential(ctx, query.repo) { GitHubReviewLifecycle.call(query, it) }

    /** Always called after the existing Android CLI gate, using a JSON argv list only. */
    fun call(ctx: Context, argv: List<String>, allowResolvedPush: (List<String>) -> Boolean): JSONObject = synchronized(lock) {
        fun bad(message: String) = JSONObject().put("ok", false).put("error", message)
        if (!BuildConfig.OWNER_GIT_RELEASE || !loaded) return bad("Native owner Git is not available in this build")
        val verb = argv.getOrNull(1)
        if (verb == "login" || verb == "status") return if (argv.size == 2) {
            login(ctx, requestOwner = verb == "login")
        } else bad("usage: wkappbot git $verb (no token, path, or arguments)")
        val operation = when {
            verb == "branch-create" && argv.size in 2..3 -> 0
            verb == "file-write" && argv.size == 4 -> 1
            verb == "file-edit" && argv.size == 5 -> 2
            verb == "commit" && argv.size == 4 -> 3
            verb == "push" && argv.size in 2..3 -> 4
            else -> return bad("usage: wkappbot git login | status | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH]")
        }
        val selectedBranch = argv.getOrNull(2)?.takeIf { operation == 0 || operation == 4 }
        if (selectedBranch != null && !OwnerGitBranch.valid(selectedBranch)) return bad("Invalid Git branch name")
        val file = argv.getOrNull(2)?.takeIf { operation in 1..3 }
        val value = argv.getOrNull(3)
        val replace = argv.getOrNull(4)
        if (file != null && !OwnerGitPath.valid(file)) return bad("Use a file path relative to the selected Git checkout")
        if (listOfNotNull(value, replace).any { '\u0000' in it || it.toByteArray(Charsets.UTF_8).size > OwnerGitPath.TEXT_BYTE_LIMIT })
            return bad("Invalid or oversized text")
        try {
            val state = prefs(ctx)
            val repository = state.getString("repo", null)?.takeIf(repositoryPattern::matches)
                ?: return bad("Run wkappbot git login to connect the repository")
            val exact = state.getBoolean(EXACT_BRANCH, false)
            val previous = OwnerGitBranch.stored(state.getString("branch", null), exact)
            val legacy = state.getString(LEGACY_CHECKOUT_BRANCH, null) ?: previous?.takeIf { !exact }
            val branch = (selectedBranch ?: previous) ?: return bad("Select a branch with git branch-create BRANCH")
            // The legacy two-argument push must be judged with the exact branch it will use.
            if (operation == 4 && selectedBranch == null && !allowResolvedPush(listOf("git", "push", branch)))
                return bad("WKAppBot harness refused the command or could not verify it.")
            var token = state.getString("token", null) ?: return bad("Run wkappbot git login to connect GitHub")
            if (GitHubOwnerAuth.isUserToken(token)) {
                val config = githubSignIn ?: return bad("GitHub App sign-in is not provisioned in this build")
                if (config.clientId != state.getString("githubClient", null)) return bad("Connect GitHub again")
                val result = access(state, config, rotate = operation == 0 || operation == 4)
                token = result.token ?: return bad(if (result.outcome == Outcome.RETRY)
                    "GitHub credential refresh temporarily unavailable; retry later"
                    else if (result.outcome == Outcome.REFRESH_AVAILABLE) "Run wkappbot git login to refresh GitHub without reopening approval"
                    else "GitHub sign-in expired or revoked; run wkappbot git login again")
                // The provider's live check is needed for network clone/push, not for local file/commit commands.
                if (operation == 0 || operation == 4) {
                    val enabled = runCatching { GitHubOwnerAuth(config).canUse(token,
                        GitHubOwnerAuth.Repo(state.getLong("githubRepoId", 0), repository)) }.getOrDefault(false)
                    if (!enabled) return bad("Could not verify current GitHub installation and repository access")
                }
            } else if (!tokenPattern.matches(token)) {
                return bad("Run wkappbot git login to connect GitHub")
            }
            if (listOfNotNull(token, state.getString("refresh", null)).any { secret ->
                    value?.contains(secret) == true || replace?.contains(secret) == true }) return bad("Refusing to store a credential in a Git file")
            val lease = state.getString("lease", null)?.let(UUID::fromString)?.toString() ?: return bad("No enrollment")
            val url = "https://github.com/$repository.git"
            val root = ctx.noBackupFilesDir.canonicalFile
            val parent = File(root, "wk-owner-git")
            if ((!parent.isDirectory && !parent.mkdir()) || parent.canonicalFile != parent)
                return bad("Private Git directory unavailable")
            val legacyCheckout = File(parent, lease)
            val checkout = if (branch == legacy && legacyCheckout.exists()) legacyCheckout
                else File(parent, "$lease-${OwnerGitBranch.storageKey(branch)}")
            if (checkout.canonicalFile != checkout ||
                (checkout.exists() && (File(checkout, ".git").canonicalFile != File(checkout, ".git") ||
                    !File(checkout, ".git").isDirectory))) return bad("Private checkout unavailable")
            // Port of the kih .githooks gates (libgit2 runs no hooks). Fails closed: no rule table, no write.
            if (operation in 1..4) {
                val rules = OwnerGitPreflight.parse(runCatching {
                    ctx.assets.open(OwnerGitPreflight.ASSET).use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull())
                    ?: return bad("preflight refused: rule table unavailable")
                val content: ByteArray? = when (operation) {
                    1 -> value?.toByteArray(Charsets.UTF_8)
                    2 -> replace?.toByteArray(Charsets.UTF_8)
                    3 -> file?.let { File(checkout, it) }?.takeIf { f -> f.isFile && f.canonicalFile.startsWith(checkout) }
                        ?.let { f -> runCatching { f.readBytes() }.getOrNull() }
                    else -> null
                }
                rules.check(verb!!, repository, branch, file, content)?.let { return bad(it) }
            }
            val ca = File(parent, "android-system-ca.pem").also { if (!it.exists()) createSystemCa(it) }
            val inputs = arrayOf(checkout.path, url, token, branch,
                ca.path, file, value, replace).map { it?.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val result = try { nativeOperation(operation, inputs) } finally { inputs[2]?.fill(0) }
            val code = result?.substringBefore(':')?.toIntOrNull() ?: 9
            if (code != 0) return bad(when (code) {
                1 -> "Invalid Git operation"
                2 -> "Select a branch with git branch-create first"
                3 -> "Checkout does not match the selected branch"
                4 -> "The existing checkout could not be opened"
                5 -> "Git HTTPS, TLS trust or credential verification failed"
                6 -> "File missing, not regular, or edit did not match exactly once"
                7 -> "No changes for the selected file"
                8 -> "Remote rejected the branch update; no force push was attempted"
                else -> "Native Git operation failed"
            })
            if (operation == 0 && (branch != previous || !exact)) {
                if (!state.edit().putString("branch", branch).putBoolean(EXACT_BRANCH, true)
                    .putString(LEGACY_CHECKOUT_BRANCH, legacy).commit()) return bad("Could not save the selected branch")
            }
            JSONObject().put("ok", true).put("backend", "android-libgit2")
                .put("branch", branch).put("operation", verb).apply {
                    if (operation == 3) put("commit", result?.substringAfter(':'))
                }
        } catch (_: Exception) {
            bad("Private Git enrollment or trust store unavailable")
        } catch (_: LinkageError) {
            bad("Native owner Git bridge is not included in this build")
        }
    }

    private fun login(ctx: Context, requestOwner: Boolean): JSONObject {
        val state = runCatching { prefs(ctx) }.getOrNull()
        val token = runCatching { state?.getString("token", null) }.getOrNull().orEmpty()
        val config = githubSignIn
        val bound = runCatching {
            val repo = state?.getString("repo", "").orEmpty()
            val branch = OwnerGitBranch.stored(state?.getString("branch", null), state?.getBoolean(EXACT_BRANCH, false) == true)
            val lease = state?.getString("lease", "").orEmpty()
            repositoryPattern.matches(repo) && branch != null &&
                UUID.fromString(lease).toString() == lease
        }.getOrDefault(false)
        val outcome = if (!bound) Outcome.REAUTHORIZE else if (tokenPattern.matches(token)) Outcome.READY
        else if (config != null && state != null && state.getLong("githubRepoId", 0) in config.repositories)
            runCatching { access(state, config, requestOwner).outcome }.getOrDefault(Outcome.RETRY)
        else Outcome.REAUTHORIZE
        if (outcome == Outcome.RETRY) return JSONObject().put("ok", false)
            .put("state", "credential_refresh_temporary_failure").put("error", "GitHub refresh unavailable; retry later.")
        if (outcome == Outcome.REFRESH_AVAILABLE) return JSONObject().put("ok", true)
            .put("state", "credential_refresh_available").put("credentialSource", "app-local-enrollment")
        val enrolled = outcome == Outcome.READY
        if (enrolled) {
            if (requestOwner) GitHubOwnerPrompt.clear(ctx)
            return JSONObject().put("ok", true).put("state", "credential_enrolled")
                .put("credentialSource", "app-local-enrollment")
                .put("message", "The enrolled credential will be verified by GitHub when used.")
        }
        if (!requestOwner) return JSONObject().put("ok", true).put("state",
            if (config == null) "sign_in_unavailable" else GitHubOwnerPrompt.status())
        if (config == null) return JSONObject().put("ok", false).put("state", "sign_in_unavailable")
            .put("error", "GitHub App sign-in is not provisioned in this build. Use an already enrolled local credential.")
        GitHubOwnerPrompt.requestOwner(ctx)
        return JSONObject().put("ok", false).put("state", "owner_approval_required")
            .put("error", "앱봇의 두 번째 탭에서 GitHub 로그인을 진행해 주세요.")
    }

    private fun createSystemCa(ca: File) {
        val source = File("/system/etc/security/cacerts")
        val platform = File("/apex/com.android.conscrypt/cacerts")
        val dir = if (!platform.list().isNullOrEmpty()) platform else source
        val entries = dir.listFiles().orEmpty().filter { it.isFile && it.length() in 20..16_384 }.sortedBy { it.name }
        check(entries.isNotEmpty() && entries.size <= 512)
        val tmp = File(ca.parentFile, "certificates-${UUID.randomUUID()}.tmp")
        try {
            tmp.outputStream().use { output ->
                for (cert in entries) {
                    val pem = cert.readBytes()
                    check(pem.size <= 16_384 && pem.toString(Charsets.US_ASCII).contains("-----BEGIN CERTIFICATE-----"))
                    output.write(pem)
                    output.write('\n'.code)
                }
            }
            check(tmp.renameTo(ca))
        } finally {
            tmp.delete()
        }
    }
}
