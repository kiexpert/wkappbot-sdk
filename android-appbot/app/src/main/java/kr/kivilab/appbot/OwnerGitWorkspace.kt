package kr.kivilab.appbot

import android.content.Context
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
    private external fun nativeOperation(operation: Int, args: Array<ByteArray?>): String?

    private fun prefs(ctx: Context) = EncryptedSharedPreferences.create(ctx, "wk_owner_git_enrollment",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    fun enroll(ctx: Context, repository: String, branch: String, token: String): Boolean = synchronized(lock) {
        check(BuildConfig.OWNER_GIT_RELEASE) { "Owner Git is not enabled in this build" }
        require(repositoryPattern.matches(repository) && OwnerGitBranch.valid(branch) &&
            tokenPattern.matches(token)) { "Use owner/repo, an exact Git branch name, and a fine-grained GitHub token." }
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

    fun enrollGitHub(ctx: Context, repo: GitHubOwnerAuth.Repo, session: GitHubOwnerAuth.Session): String? =
        synchronized(lock) {
            val config = githubSignIn ?: return@synchronized null
            if (repo.id !in config.repositories || !repositoryPattern.matches(repo.fullName) ||
                !GitHubOwnerAuth.isUserToken(session.token) ||
                !GitHubOwnerAuth.isCurrent(session.issued, session.expires, System.currentTimeMillis())) return@synchronized null
            // Recheck the owner-selected immutable ID and canonical name before saving.
            if (!GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)).canUse(session.token, repo)) return@synchronized null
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
            if (state.edit().clear().putString("repo", repo.fullName).putString("branch", branch)
                    .putBoolean(EXACT_BRANCH, true).putString(LEGACY_CHECKOUT_BRANCH, legacy)
                    .putString("token", session.token).putString("lease", lease)
                    .putString("githubClient", config.clientId)
                    .putLong("githubRepoId", repo.id).putLong("issued", session.issued)
                    .putLong("expires", session.expires).commit()) branch else null
        }

    fun revoke(ctx: Context): Boolean = synchronized(lock) {
        // Keep only non-secret checkout identity so a future sign-in resumes the same branch.
        prefs(ctx).edit().remove("token").remove("issued").remove("expires").commit()
    }

    /** Uses the same exact repository binding and live installation check as native Git. */
    private fun withRepositoryCredential(ctx: Context, target: String, execute: (String) -> JSONObject): JSONObject = synchronized(lock) {
        val config = githubSignIn ?: return GitHubWriteTools.error("github_app_unavailable")
        val state = runCatching { prefs(ctx) }.getOrNull()
            ?: return GitHubWriteTools.error("github_enrollment_unavailable")
        val token = state.getString("token", null).orEmpty()
        val repo = state.getString("repo", null)
        val id = state.getLong("githubRepoId", 0)
        if (repo != target || id !in config.repositories || state.getString("githubClient", null) != config.clientId ||
            !GitHubOwnerAuth.isUserToken(token) ||
            !GitHubOwnerAuth.isCurrent(state.getLong("issued", 0), state.getLong("expires", 0), System.currentTimeMillis()))
            return GitHubWriteTools.error("github_no_matching_current_enrollment")
        if (!runCatching { GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)).canUse(token, GitHubOwnerAuth.Repo(id, target)) }.getOrDefault(false))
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

    /** Read access for the router: the same exact binding and live check as every other owner GitHub call. */
    fun githubReads(ctx: Context) = object : GitHubReadRouter.Owner {
        override fun read(repo: String, run: (String) -> JSONObject) = withRepositoryCredential(ctx, repo, run)
        override fun issue(query: GitHubIssueDetails.Query) = githubIssueDetails(ctx, query)
        override fun enrolledRepository(): String? = synchronized(lock) { runCatching { prefs(ctx).getString("repo", null) }.getOrNull() }
    }

    fun githubWrite(ctx: Context, op: GitHubWriteTools.Operation): JSONObject =
        withRepositoryCredential(ctx, op.repo) { GitHubWriteTools.send(op, it) }

    fun githubReviewLifecycle(ctx: Context, query: GitHubReviewLifecycle.Query): JSONObject =
        withRepositoryCredential(ctx, query.repo) { GitHubReviewLifecycle.call(query, it) }

    /** Always called after the existing Android CLI gate, using a JSON argv list only. */
    fun call(ctx: Context, argv: List<String>, allowResolvedPush: (List<String>) -> Boolean): JSONObject = synchronized(lock) {
        fun bad(message: String) = JSONObject().put("ok", false).put("error", message)
        if (!BuildConfig.OWNER_GIT_RELEASE || !loaded) return bad("Native owner Git is not available in this build")
        val verb = argv.getOrNull(1)
        if (verb == "login") return if (argv.size == 2) {
            login(ctx, requestOwner = true)
        } else bad("usage: wkappbot git login (no token, path, or arguments)")
        val operation = when {
            verb == "branch-create" && argv.size in 2..3 -> 0
            verb == "file-write" && argv.size == 4 -> 1
            verb == "file-edit" && argv.size == 5 -> 2
            verb == "commit" && argv.size == 4 -> 3
            verb == "push" && argv.size in 2..3 -> 4
            else -> return bad("usage: wkappbot git login | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH]")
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
            val token = state.getString("token", null) ?: return bad("Run wkappbot git login to connect GitHub")
            if (GitHubOwnerAuth.isUserToken(token)) {
                val config = githubSignIn ?: return bad("GitHub App sign-in is not provisioned in this build")
                if (config.clientId != state.getString("githubClient", null)) return bad("Connect GitHub again")
                if (!GitHubOwnerAuth.isCurrent(state.getLong("issued", 0), state.getLong("expires", 0),
                        System.currentTimeMillis())) {
                    state.edit().remove("token").remove("issued").remove("expires").commit()
                    return bad("GitHub sign-in expired; run wkappbot git login again")
                }
                // The provider's live check is needed for network clone/push, not for local file/commit commands.
                if (operation == 0 || operation == 4) {
                    val enabled = runCatching { GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)).canUse(token,
                        GitHubOwnerAuth.Repo(state.getLong("githubRepoId", 0), repository)) }.getOrDefault(false)
                    if (!enabled) return bad("Could not verify current GitHub installation and repository access")
                }
            } else if (!tokenPattern.matches(token)) {
                return bad("Run wkappbot git login to connect GitHub")
            }
            if (value?.contains(token) == true || replace?.contains(token) == true) return bad("Refusing to store a credential in a Git file")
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
                rules.check(verb!!, repository, branch, file, content, message = if (operation == 3) value else null)?.let { return bad(it) }
            }
            val ca = File(parent, "android-system-ca.pem").also { if (!it.exists()) createSystemCa(it) }
            val inputs = arrayOf(checkout.path, url, token, branch,
                ca.path, file, value, replace).map { it?.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val result = try { nativeOperation(operation, inputs) } finally { inputs[2]?.fill(0) }
            val code = result?.substringBefore(':')?.toIntOrNull() ?: 9
            fun note(ok: Boolean, error: String?) = runCatching {
                writeJournal(ctx, repository, OwnerGitJournal.record(readJournal(ctx, repository), verb!!, file,
                    result?.substringAfter(':', "")?.takeIf { operation == 3 && it.isNotEmpty() }, ok, error,
                    branch, System.currentTimeMillis()))
            }
            if (code != 0) return bad(when (code) {
                1 -> "Invalid Git operation"
                2 -> "Select a branch with git branch-create first"
                3 -> "Checkout does not match the selected branch"
                4 -> "The existing checkout could not be opened"
                5 -> "Git HTTPS, TLS trust or credential verification failed"
                6 -> "File missing, not regular, or edit did not match exactly once"
                7 -> "No changes for the selected file"
                8 -> "Remote rejected the branch update; no force push was attempted"
                10 -> "GitHub credential authentication failed; check wkappbot git status and reconnect using wkappbot git login if needed"
                11 -> "Git HTTPS certificate verification failed; check the trusted connection before retrying"
                else -> "Native Git operation failed"
            }.also { note(false, it) })
            note(true, null)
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

    /** Read-only view for the git read verbs: login state, enrolled repository and branch, journal. */
    fun held(ctx: Context): OwnerGitReads.Held = synchronized(lock) {
        val state = if (BuildConfig.OWNER_GIT_RELEASE) runCatching { prefs(ctx) }.getOrNull() else null
        val login = if (!BuildConfig.OWNER_GIT_RELEASE) JSONObject().put("state", "owner_git_not_in_this_build")
            else login(ctx, requestOwner = false)
        val repository = runCatching { state?.getString("repo", null) }.getOrNull()?.takeIf(repositoryPattern::matches)
        val branch = runCatching { state?.let {
            OwnerGitBranch.stored(it.getString("branch", null), it.getBoolean(EXACT_BRANCH, false)) } }.getOrNull()
        OwnerGitReads.Held(login, repository, branch, repository?.let { readJournal(ctx, it) } ?: JSONObject())
    }

    private fun journalFile(ctx: Context) = File(ctx.noBackupFilesDir, "wk-owner-git-journal.json")

    private fun readJournal(ctx: Context, repository: String): JSONObject =
        runCatching { JSONObject(journalFile(ctx).readText()).getJSONObject(repository) }.getOrDefault(JSONObject())

    private fun writeJournal(ctx: Context, repository: String, journal: JSONObject) {
        val all = runCatching { JSONObject(journalFile(ctx).readText()) }.getOrDefault(JSONObject())
        journalFile(ctx).writeText(all.put(repository, journal).toString())
    }

    private fun login(ctx: Context, requestOwner: Boolean): JSONObject {
        val config = githubSignIn
        val local = runCatching {
            val state = prefs(ctx)
            val token = state.getString("token", null).orEmpty()
            val repo = state.getString("repo", "").orEmpty()
            val branch = OwnerGitBranch.stored(state.getString("branch", null), state.getBoolean(EXACT_BRANCH, false))
            val lease = state.getString("lease", "").orEmpty()
            val bindingValid = repositoryPattern.matches(repo) && branch != null &&
                runCatching { UUID.fromString(lease).toString() == lease }.getOrDefault(false)
            val credential = when {
                token.isEmpty() -> OwnerGitLoginStatus.Credential.NONE
                tokenPattern.matches(token) -> OwnerGitLoginStatus.Credential.PAT
                GitHubOwnerAuth.isUserToken(token) -> OwnerGitLoginStatus.Credential.APP_USER
                else -> OwnerGitLoginStatus.Credential.UNKNOWN
            }
            val appMatches = config != null && config.clientId == state.getString("githubClient", null) &&
                state.getLong("githubRepoId", 0) in config.repositories
            OwnerGitLoginStatus.evaluate(true, bindingValid, credential, appMatches,
                state.getLong("issued", 0), state.getLong("expires", 0), System.currentTimeMillis())
        }.getOrDefault(OwnerGitLoginStatus.Local.STORE_UNAVAILABLE)
        if (local == OwnerGitLoginStatus.Local.ENROLLED) {
            if (requestOwner) GitHubOwnerPrompt.clear(ctx)
            return JSONObject().put("ok", true).put("state", local.wire)
                .put("credentialSource", "app-local-enrollment")
                .put("message", "The enrolled credential will be verified by GitHub when used.")
        }
        if (local == OwnerGitLoginStatus.Local.STORE_UNAVAILABLE) return JSONObject()
            .put("ok", false).put("state", local.wire)
            .put("error", "The private Git enrollment could not be read. No sign-in prompt was opened.")
        if (!requestOwner) {
            val pending = GitHubOwnerPrompt.status()
            val phase = when {
                pending != "not_enrolled" && config != null -> pending
                local != OwnerGitLoginStatus.Local.NONE -> local.wire
                config == null -> "sign_in_unavailable"
                else -> local.wire
            }
            return JSONObject().put("ok", true).put("state", phase)
                .put("localCredentialState", local.wire).put("signInAvailable", config != null)
        }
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
