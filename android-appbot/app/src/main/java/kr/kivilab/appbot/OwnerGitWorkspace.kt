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
    /** Held by enroll, revoke, the sign-in paths (network work included) and exec auth. core_status never takes it (see [loginState]). */
    internal val lock = Any()
    private const val STORE_NAME = "wk_owner_git_enrollment"
    private external fun nativeOperation(operation: Int, args: Array<ByteArray?>): String?

    private fun prefs(ctx: Context) = EncryptedSharedPreferences.create(ctx, STORE_NAME,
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

    /** Set only by the debug build's CI fixture, together with its loopback GitHub stand-in; never in a release. */
    @Volatile var debugSignIn: GitHubOwnerAuth.Config? = null
    val signInBuild: Boolean get() = BuildConfig.OWNER_GIT_RELEASE || BuildConfig.DEBUG && debugSignIn != null

    val githubSignIn: GitHubOwnerAuth.Config? get() = if (BuildConfig.DEBUG && debugSignIn != null) debugSignIn
        else if (BuildConfig.OWNER_GIT_RELEASE) {
        GitHubOwnerAuth.Config.parse(BuildConfig.OWNER_GITHUB_CLIENT, BuildConfig.OWNER_GITHUB_APP,
            BuildConfig.OWNER_GITHUB_INSTALLATION, BuildConfig.OWNER_GITHUB_REPOSITORIES)
    } else null

    private const val BINDINGS = "repos"
    private const val REFRESH = "refresh"
    private const val REFRESH_EXPIRES = "refreshExpires"
    private const val RENEWED_AT = "renewedAt"

    /** The grant's access token and, when GitHub sent one, its refresh token: one editor, so one commit saves both. */
    private fun android.content.SharedPreferences.Editor.putGrant(s: GitHubOwnerAuth.Session): android.content.SharedPreferences.Editor {
        putString("token", s.token).putLong("issued", s.issued).putLong("expires", s.expires)
        val refresh = s.refresh ?: return this // a reply without one never removes the saved one
        return putString(REFRESH, refresh).putLong(REFRESH_EXPIRES, s.refreshExpires)
    }

    /** What a renewal check did. [PENDING] keeps the saved sign-in for a later call. */
    internal enum class Renew { NOT_DUE, RENEWED, PENDING, REFUSED }

    /** The refresh token GitHub last refused and when: it is offered again after [ASK_AGAIN_MS], never thrown away. */
    private var refused: Pair<String, Long>? = null
    private const val ASK_AGAIN_MS = 5 * 60 * 1000L

    /**
     * Renews the saved GitHub sign-in when it is due and holds a refresh token. Caller holds [lock]. The new pair is saved
     * in one commit. Nothing GitHub answers removes a saved sign-in: only [revoke] or a completed new sign-in does.
     */
    private fun renewIfDue(ctx: Context, state: android.content.SharedPreferences, config: GitHubOwnerAuth.Config): Renew =
        renewIfDue(state, config, GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)), System.currentTimeMillis(),
            android.os.SystemClock.elapsedRealtime())

    internal fun renewIfDue(state: android.content.SharedPreferences, config: GitHubOwnerAuth.Config, auth: GitHubOwnerAuth,
                            now: Long, elapsed: Long): Renew {
        val refresh = state.getString(REFRESH, null) ?: return Renew.NOT_DUE
        if (!GitHubOwnerAuth.isUserToken(state.getString("token", null).orEmpty()) ||
            state.getString("githubClient", null) != config.clientId) return Renew.NOT_DUE
        // The stored lapse time of the refresh token is not judged here: the phone clock can be wrong, GitHub decides.
        if (!OwnerGitLoginStatus.renewDue(state.getLong("expires", 0), now)) return Renew.NOT_DUE
        refused?.let { (token, at) -> if (token == refresh && elapsed - at < ASK_AGAIN_MS) return Renew.REFUSED }
        return when (val outcome = auth.renew(refresh)) {
            is GitHubOwnerAuth.Renewal.Renewed -> {
                // GitHub has already spent the old refresh token: a save that fails is tried once more.
                val save = { state.edit().putGrant(outcome.session).putLong(RENEWED_AT, now).commit() }
                if (save() || save()) Renew.RENEWED else Renew.PENDING
            }
            GitHubOwnerAuth.Renewal.Refused -> {
                refused = refresh to elapsed
                Renew.REFUSED
            }
            GitHubOwnerAuth.Renewal.Unavailable -> Renew.PENDING
        }
    }

    /** The stored list, or an older app's single enrollment as a list of one. */
    private fun bindings(state: android.content.SharedPreferences): OwnerGitBindings {
        state.getString(BINDINGS, null)?.let { return OwnerGitBindings.decode(it) ?: OwnerGitBindings.EMPTY }
        return OwnerGitBindings.single(state.getString("repo", null), state.getLong("githubRepoId", 0),
            state.getString("branch", null), state.getBoolean(EXACT_BRANCH, false),
            state.getString(LEGACY_CHECKOUT_BRANCH, null), state.getString("lease", null))
    }

    /** One sign-in for every ticked repository, saved in one commit. Returns the enrolled names, or null and saves nothing. */
    fun enrollGitHub(ctx: Context, repos: List<GitHubOwnerAuth.Repo>, session: GitHubOwnerAuth.Session): List<String>? =
        synchronized(lock) {
            val config = githubSignIn ?: return@synchronized null
            if (repos.isEmpty() || repos.any { it.id <= 0 || !repositoryPattern.matches(it.fullName) } ||
                !GitHubOwnerAuth.isUserToken(session.token) ||
                !GitHubOwnerAuth.isCurrent(session.issued, session.expires, System.currentTimeMillis())) return@synchronized null
            // Recheck every owner-ticked immutable ID and canonical name before saving.
            val usable = GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)).repositoriesFor(session.token)
            if (!usable.containsAll(repos)) return@synchronized null
            val state = prefs(ctx)
            val next = bindings(state).enroll(repos.map { it.id to it.fullName }, { UUID.randomUUID().toString() },
                { "owner-${UUID.randomUUID().toString().take(8)}" })
            if (!GitHubOwnerAuth.isCurrent(session.issued, session.expires, System.currentTimeMillis())) return@synchronized null
            if (state.edit().clear().putString(BINDINGS, next.encode()).putGrant(session)
                    .putString("githubClient", config.clientId).commit())
                next.entries.map { it.repo } else null
        }

    fun revoke(ctx: Context): Boolean = synchronized(lock) { revoke(prefs(ctx)) }

    /** The owner's own disconnect, the one road that removes a saved sign-in. */
    internal fun revoke(state: android.content.SharedPreferences): Boolean =
        // Keep only non-secret checkout identity so a future sign-in resumes the same branch.
        state.edit().remove("token").remove("issued").remove("expires").remove(REFRESH).remove(REFRESH_EXPIRES)
            .remove(RENEWED_AT).commit()

    /** The facts for [target] when it is enrolled, else for the current repository. */
    private fun saved(state: android.content.SharedPreferences, target: String?): SignInCause.Companion.Saved {
        val all = bindings(state)
        val entry = target?.let(all::find) ?: all.selected()
        return SignInCause.Companion.Saved(state.getString("token", null).orEmpty(), entry?.repo, entry?.id ?: 0,
            state.getString("githubClient", null), state.getLong("issued", 0), state.getLong("expires", 0))
    }

    private fun cause(state: android.content.SharedPreferences, config: GitHubOwnerAuth.Config, target: String?,
                      nativeGit: Boolean = false, renewPending: Boolean = false) =
        SignInCause.of(saved(state, target), config, target, System.currentTimeMillis(), nativeGit,
            renewPending = renewPending, isPat = tokenPattern::matches)

    /**
     * The non-secret login state word for core_status: enrolled, expired or none. Reads the local store only: no
     * renewal attempt, no login prompt and no GitHub request.
     */
    fun loginState(ctx: Context): String {
        val state = if (storeExists(ctx)) runCatching { prefs(ctx) }.getOrNull() else null
        return if (state == null) OwnerGitLoginStatus.precheckState(OwnerGitLoginStatus.Local.NONE) else loginState(state, githubSignIn)
    }

    /** Checks the store file without creating it: a missing store answers none, because prefs() would create it. */
    private fun storeExists(ctx: Context): Boolean =
        runCatching { java.io.File(ctx.applicationInfo.dataDir, "shared_prefs/$STORE_NAME.xml").exists() }.getOrDefault(false)

    /**
     * The login word from a given store and config. Takes no lock: it only reads, so core_status never waits behind a
     * push, a sign-in or a renewal that holds [lock].
     */
    internal fun loginState(state: android.content.SharedPreferences, config: GitHubOwnerAuth.Config?): String {
        val local = runCatching {
            val token = state.getString("token", null).orEmpty()
            val entry = bindings(state).selected()
            val repo = entry?.repo.orEmpty()
            val branch = entry?.let { OwnerGitBranch.stored(it.branch, it.exact) }
            val lease = entry?.lease.orEmpty()
            val bindingValid = repositoryPattern.matches(repo) && branch != null &&
                runCatching { UUID.fromString(lease).toString() == lease }.getOrDefault(false)
            val credential = when {
                token.isEmpty() -> OwnerGitLoginStatus.Credential.NONE
                tokenPattern.matches(token) -> OwnerGitLoginStatus.Credential.PAT
                GitHubOwnerAuth.isUserToken(token) -> OwnerGitLoginStatus.Credential.APP_USER
                else -> OwnerGitLoginStatus.Credential.UNKNOWN
            }
            val appMatches = config != null && config.clientId == state.getString("githubClient", null) &&
                (entry?.id ?: 0) > 0
            OwnerGitLoginStatus.evaluate(true, bindingValid, credential, appMatches,
                state.getLong("issued", 0), state.getLong("expires", 0), System.currentTimeMillis())
        }.getOrDefault(OwnerGitLoginStatus.Local.NONE)
        return OwnerGitLoginStatus.precheckState(local)
    }

    /** Why a write for [target] cannot work with what is saved, or null. A due renewal runs first. An unreadable store stays with the call itself. */
    fun signInProblem(ctx: Context, target: String?, nativeGit: Boolean = false): SignInCause? = synchronized(lock) {
        val config = githubSignIn ?: return@synchronized null
        runCatching {
            val state = prefs(ctx)
            cause(state, config, target, nativeGit, renewPending = renewIfDue(ctx, state, config) == Renew.PENDING)
        }.getOrNull()
    }

    /**
     * The credential for one bundled `exec gh` run: the saved Owner Git token, renewed once first when it is due
     * ([renewIfDue]). The token is handed back only inside [ExecGhAuth.Result.Granted] for the gh child's own
     * environment — never logged, never written to a file. [ExecGhAuth.Result.Off] when this build has no Owner Git
     * GitHub sign-in (debug / emulator: gh runs unauthenticated as before); no sign-in, an expired one, a failed
     * renewal or an unreadable store is a [ExecGhAuth.Result.Refused] with a fixed code and the next step.
     */
    fun execGhAuth(ctx: Context): ExecGhAuth.Result = synchronized(lock) {
        val config = githubSignIn ?: return@synchronized ExecGhAuth.Result.Off
        val state = runCatching { prefs(ctx) }.getOrNull()
            ?: return@synchronized ExecGhAuth.Result.Refused("enrollment_store_unavailable",
                "The private Git enrollment could not be read. Run `wkappbot git login` to connect GitHub.")
        execGhAuth(state, config, GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)),
            System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
    }

    /** The same decision from a given store and auth client: one renewal attempt when due, then the token or the reason. */
    internal fun execGhAuth(state: android.content.SharedPreferences, config: GitHubOwnerAuth.Config,
                            auth: GitHubOwnerAuth, now: Long, elapsed: Long): ExecGhAuth.Result {
        val stored = state.getString("token", null).orEmpty()
        // A legacy fine-grained PAT enrollment has no expiry or refresh; it is granted only with a bound repository.
        if (tokenPattern.matches(stored)) {
            return if (bindings(state).selected() != null) ExecGhAuth.Result.Granted(stored)
                else ExecGhAuth.Result.Refused(ExecGhAuth.NOT_ENROLLED, SignInCause.NOT_SIGNED_IN.message)
        }
        val renew = renewIfDue(state, config, auth, now, elapsed)
        val cause = cause(state, config, null, renewPending = renew == Renew.PENDING)
        if (cause != null) return ExecGhAuth.Result.Refused(
            if (cause == SignInCause.NOT_SIGNED_IN) ExecGhAuth.NOT_ENROLLED else cause.code, cause.message)
        return ExecGhAuth.Result.Granted(state.getString("token", null).orEmpty())
    }

    private fun enrolledIds(ctx: Context): Set<Long> = synchronized(lock) {
        runCatching { bindings(prefs(ctx)).entries.map { it.id }.toSet() }.getOrDefault(emptySet())
    }

    fun enrolledRepository(ctx: Context): String? = synchronized(lock) {
        runCatching { bindings(prefs(ctx)).selected()?.repo }.getOrNull()
    }

    /** Uses the same exact repository binding and live installation check as native Git. */
    private fun withRepositoryCredential(ctx: Context, target: String, verb: String? = null,
                                         execute: (String) -> JSONObject): JSONObject = synchronized(lock) {
        val config = githubSignIn ?: return GitHubWriteTools.error("github_app_unavailable")
        val state = runCatching { prefs(ctx) }.getOrNull()
            ?: return GitHubWriteTools.error("github_enrollment_unavailable")
        val renew = renewIfDue(ctx, state, config)
        cause(state, config, target, renewPending = renew == Renew.PENDING)?.let { return it.error(bindings(state).selected()?.repo) }
        val token = state.getString("token", null).orEmpty()
        val id = bindings(state).find(target)?.id ?: return SignInCause.OTHER_REPOSITORY.error()
        val access = runCatching { GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)).access(token) }.getOrNull()
        if (access == null || GitHubOwnerAuth.Repo(id, target) !in access.repositories)
            return GitHubWriteTools.error("github_installation_not_verified")
                .apply { access?.refusal?.let { put("reason", it.code) } }
        val reply = execute(token)
        if (verb == null) reply else GitHubPermissionNeed.explain(reply, verb, access.permissions)
    }

    /** The existing owner-ticked repo and live installation check, returning only nonsecret identity. */
    internal fun verifyWatchRepo(ctx: Context, target: String): JSONObject = synchronized(lock) {
        val state = runCatching { prefs(ctx) }.getOrNull() ?: return GitHubWriteTools.error("github_enrollment_unavailable")
        val entry = bindings(state).entries.firstOrNull { it.repo.equals(target, true) }
            ?: return GitHubWriteTools.error("repository_not_enrolled")
        withRepositoryCredential(ctx, entry.repo) {
            JSONObject().put("ok", true).put("repo", entry.repo).put("repoId", entry.id)
        }
    }

    internal fun watchStillEnrolled(ctx: Context, repoId: Long, repo: String): Boolean {
        // Recheck live installation access, not just a stale local binding. No token leaves this method.
        val check=verifyWatchRepo(ctx,repo)
        return check.optBoolean("ok") && check.optLong("repoId")==repoId && check.optString("repo").equals(repo,true)
    }

    fun githubIssueDetails(ctx: Context, query: GitHubIssueDetails.Query): JSONObject = synchronized(lock) {
        val state = runCatching { prefs(ctx) }.getOrNull()
            ?: return GitHubWriteTools.error("github_enrollment_unavailable")
        val all = bindings(state)
        val current = all.selected() ?: return SignInCause.NOT_SIGNED_IN.error()
        val named = query.repo?.let { name -> all.entries.firstOrNull { it.repo.equals(name, true) } }
            ?: query.repoId?.let(all::byId)
        if ((query.repo != null || query.repoId != null) && (named == null ||
                query.repoId != null && query.repoId != named.id)) return SignInCause.OTHER_REPOSITORY.error(current.repo)
        val repo = (named ?: current).repo
        withRepositoryCredential(ctx, repo) { GitHubIssueDetails.call(query.copy(repo=repo), it, repo) }
    }

    /** Read access for the router: the same exact binding and live check as every other owner GitHub call. */
    fun githubReads(ctx: Context) = object : GitHubReadRouter.Owner {
        override fun read(repo: String, run: (String) -> JSONObject) = withRepositoryCredential(ctx, repo) { token ->
            // The installation can list more than the owner ticked: only the enrolled ones are named.
            GitHubPinned.cut(run(token), enrolledIds(ctx))
        }
        override fun issue(query: GitHubIssueDetails.Query) = githubIssueDetails(ctx, query)
        override fun enrolledRepository(): String? = this@OwnerGitWorkspace.enrolledRepository(ctx)
    }

    fun githubWrite(ctx: Context, op: GitHubWriteTools.Operation): JSONObject =
        withRepositoryCredential(ctx, op.repo, op.verb) { GitHubWriteTools.send(op, it) }

    fun githubReviewLifecycle(ctx: Context, query: GitHubReviewLifecycle.Query): JSONObject =
        withRepositoryCredential(ctx, query.repo, query.verb) { GitHubReviewLifecycle.call(query, it) }

    /** Always called after the existing Android CLI gate, using a JSON argv list only. */
    fun call(ctx: Context, argv: List<String>, allowResolvedPush: (List<String>) -> Boolean): JSONObject = synchronized(lock) {
        fun bad(message: String) = JSONObject().put("ok", false).put("error", message)
        if (!BuildConfig.OWNER_GIT_RELEASE || !loaded) return bad("Native owner Git is not available in this build")
        val verb = argv.getOrNull(1)
        if (verb == "login" || verb == "status") return if (argv.size == 2) {
            login(ctx, requestOwner = verb == "login")
        } else bad("usage: wkappbot git $verb (no token, path, or arguments)")
        if (verb == "use") {
            if (argv.size != 3) return bad("usage: wkappbot git use OWNER/REPO")
            val state = runCatching { prefs(ctx) }.getOrNull() ?: return bad("Private Git enrollment unavailable")
            val next = bindings(state).use(argv[2])
                ?: return bad("That repository was not ticked at sign-in; wkappbot git status lists the enrolled ones")
            return if (state.edit().putString(BINDINGS, next.encode()).commit()) JSONObject().put("ok", true).put("repository", argv[2])
                else bad("Could not save the selected repository")
        }
        val operation = when {
            verb == "branch-create" && argv.size in 2..3 -> 0
            verb == "file-write" && argv.size == 4 -> 1
            verb == "file-edit" && argv.size == 5 -> 2
            verb == "commit" && argv.size == 4 -> 3
            verb == "push" && argv.size in 2..3 -> 4
            else -> return bad("usage: wkappbot git login | status | use OWNER/REPO | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH]")
        }
        val selectedBranch = argv.getOrNull(2)?.takeIf { operation == 0 || operation == 4 }
        if (selectedBranch != null && !OwnerGitBranch.valid(selectedBranch)) return bad("Invalid Git branch name")
        val file = argv.getOrNull(2)?.takeIf { operation in 1..3 }
        val value = argv.getOrNull(3)
        val replace = argv.getOrNull(4)
        if (file != null && !OwnerGitPath.valid(file)) return bad("Use a file path relative to the selected Git checkout")
        if (listOfNotNull(value, replace).any { '\u0000' in it }) return bad("Invalid text: a NUL character is not allowed")
        listOfNotNull(value, replace).firstOrNull { it.toByteArray(Charsets.UTF_8).size > OwnerGitPath.TEXT_BYTE_LIMIT }?.let {
            return bad("Oversized text: ${it.toByteArray(Charsets.UTF_8).size} bytes is over the ${OwnerGitPath.TEXT_BYTE_LIMIT}-byte limit for one git argument; split the file or write it in smaller edits")
        }
        try {
            val state = prefs(ctx)
            val all = bindings(state)
            val entry = all.selected()?.takeIf { repositoryPattern.matches(it.repo) }
                ?: return bad("Run wkappbot git login to connect the repository")
            val repository = entry.repo
            val exact = entry.exact
            val previous = OwnerGitBranch.stored(entry.branch, exact)
            val legacy = entry.legacy ?: previous?.takeIf { !exact }
            val branch = (selectedBranch ?: previous) ?: return bad("Select a branch with git branch-create BRANCH")
            // The legacy two-argument push must be judged with the exact branch it will use.
            if (operation == 4 && selectedBranch == null && !allowResolvedPush(listOf("git", "push", branch)))
                return bad("WKAppBot harness refused the command or could not verify it.")
            val renew = githubSignIn?.let { renewIfDue(ctx, state, it) } ?: Renew.NOT_DUE
            val token = state.getString("token", null) ?: return bad("Run wkappbot git login to connect GitHub")
            if (GitHubOwnerAuth.isUserToken(token)) {
                val config = githubSignIn ?: return bad("GitHub App sign-in is not provisioned in this build")
                if (config.clientId != state.getString("githubClient", null)) return bad("Connect GitHub again")
                if (!GitHubOwnerAuth.isCurrent(state.getLong("issued", 0), state.getLong("expires", 0),
                        System.currentTimeMillis())) {
                    if (renew == Renew.PENDING) return bad("GitHub could not be reached to renew the sign-in; the saved sign-in is kept. Repeat this call shortly.")
                    return bad("GitHub sign-in expired; run wkappbot git login again")
                }
                // The provider's live check is needed for network clone/push, not for local file/commit commands.
                if (operation == 0 || operation == 4) {
                    val enabled = runCatching { GitHubOwnerAuth(config, GitHubEndpoints.current(ctx)).canUse(token,
                        GitHubOwnerAuth.Repo(entry.id, repository)) }.getOrDefault(false)
                    if (!enabled) return bad("Could not verify current GitHub installation and repository access")
                }
            } else if (!tokenPattern.matches(token)) {
                return bad("Run wkappbot git login to connect GitHub")
            }
            if (value?.contains(token) == true || replace?.contains(token) == true) return bad("Refusing to store a credential in a Git file")
            val lease = entry.lease?.let(UUID::fromString)?.toString() ?: return bad("No enrollment")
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
                // file-edit: say which part failed (missing file, OLD not found, OLD matches more than once) before the native edit.
                if (operation == 2 && file != null) {
                    val target = File(checkout, file).takeIf { it.isFile && it.canonicalFile.startsWith(checkout) }
                    OwnerGitEdit.refusal(file, target?.let { f -> runCatching { f.readBytes() }.getOrNull() },
                        value ?: "")?.let { return bad(it) }
                }
                rules.check(verb!!, repository, branch, file, content, message = if (operation == 3) value else null)?.let { return bad(it) }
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
                10 -> "GitHub credential authentication failed; check wkappbot git status and reconnect using wkappbot git login if needed"
                11 -> "Git HTTPS certificate verification failed; check the trusted connection before retrying"
                else -> "Native Git operation failed"
            })
            if (operation == 0 && (branch != previous || !exact)) {
                if (!state.edit().putString(BINDINGS, all.with(entry.copy(branch = branch, exact = true, legacy = legacy)).encode())
                        .commit()) return bad("Could not save the selected branch")
            }
            JSONObject().put("ok", true).put("backend", "android-libgit2").put("repository", repository)
                .put("branch", branch).put("operation", verb).apply {
                    if (operation == 3) put("commit", result?.substringAfter(':'))
                }
        } catch (_: Exception) {
            bad("Private Git enrollment or trust store unavailable")
        } catch (_: LinkageError) {
            bad("Native owner Git bridge is not included in this build")
        }
    }

    private fun login(ctx: Context, requestOwner: Boolean): JSONObject = loginAnswer(ctx, requestOwner).apply {
        // `git status` also shows what the last sign-in page run saw (no value, code or account name).
        OwnerSignInTrace.last().takeIf { !requestOwner && it.isNotEmpty() }?.let { put("lastSignInTrace", org.json.JSONArray(it)) }
    }

    private fun loginAnswer(ctx: Context, requestOwner: Boolean): JSONObject {
        val config = githubSignIn
        var renew: Renew? = null
        var hasRefresh = false
        val local = runCatching {
            val state = prefs(ctx)
            val outcome = config?.let { renewIfDue(ctx, state, it) } ?: Renew.NOT_DUE
            renew = outcome
            hasRefresh = state.getString(REFRESH, null) != null
            val token = state.getString("token", null).orEmpty()
            val entry = bindings(state).selected()
            val repo = entry?.repo.orEmpty()
            val branch = entry?.let { OwnerGitBranch.stored(it.branch, it.exact) }
            val lease = entry?.lease.orEmpty()
            val bindingValid = repositoryPattern.matches(repo) && branch != null &&
                runCatching { UUID.fromString(lease).toString() == lease }.getOrDefault(false)
            val credential = when {
                token.isEmpty() -> OwnerGitLoginStatus.Credential.NONE
                tokenPattern.matches(token) -> OwnerGitLoginStatus.Credential.PAT
                GitHubOwnerAuth.isUserToken(token) -> OwnerGitLoginStatus.Credential.APP_USER
                else -> OwnerGitLoginStatus.Credential.UNKNOWN
            }
            val appMatches = config != null && config.clientId == state.getString("githubClient", null) &&
                (entry?.id ?: 0) > 0
            OwnerGitLoginStatus.evaluate(true, bindingValid, credential, appMatches,
                state.getLong("issued", 0), state.getLong("expires", 0), System.currentTimeMillis(),
                renewPending = outcome == Renew.PENDING)
        }.getOrDefault(OwnerGitLoginStatus.Local.STORE_UNAVAILABLE)
        if (local == OwnerGitLoginStatus.Local.ENROLLED) {
            if (requestOwner) GitHubOwnerPrompt.clear(ctx)
            return JSONObject().put("ok", true).put("state", local.wire)
                .put("credentialSource", "app-local-enrollment")
                .apply {
                    val all = runCatching { bindings(prefs(ctx)) }.getOrNull() ?: return@apply
                    put("repository", all.selected()?.repo)
                    put("repositories", org.json.JSONArray(all.entries.map { it.repo }))
                    all.selected()?.let { e -> OwnerGitBranch.stored(e.branch, e.exact)?.let { put("branch", it) } }
                }
                .putSignInFacts(ctx, renew)
                .put("message", "The enrolled credential will be verified by GitHub when used.")
        }
        if (local == OwnerGitLoginStatus.Local.STORE_UNAVAILABLE) return JSONObject()
            .put("ok", false).put("state", local.wire)
            .put("error", "The private Git enrollment could not be read. No sign-in prompt was opened.")
        val reason = OwnerGitLoginStatus.signInReason(local, hasRefresh, refreshState(hasRefresh, renew))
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
                .apply {
                    GitHubOwnerPrompt.lastOutcome()?.let { put("lastSignIn", it) }
                    GitHubOwnerPrompt.lastReason()?.let { put("lastSignInReason", it) }
                    reason?.let { put("signInReason", it) }
                }
                .putSignInFacts(ctx, renew)
        }
        if (config == null) return JSONObject().put("ok", false).put("state", "sign_in_unavailable")
            .put("error", "GitHub App sign-in is not provisioned in this build. Use an already enrolled local credential.")
            .apply { reason?.let { put("reason", it) } }
        GitHubOwnerPrompt.requestOwner(ctx)
        return JSONObject().put("ok", false).put("state", "owner_approval_required")
            .put("error", "앱봇의 두 번째 탭에서 GitHub 로그인을 진행해 주세요.")
            .apply { reason?.let { put("reason", it) } }
            .put("nextStep", JSONObject()
                .put("tab", "second (SDK)")
                .put("button", "GitHub 로그인 계속")
                .put("notification", "앱봇에서 GitHub 연결")
                .put("screen", "OwnerGitEnrollmentActivity"))
            .putSignInFacts(ctx, renew)
    }

    /** How the last renewal check reads in `git status`; a saved refresh token not yet due is [OwnerGitLoginStatus.Refresh.READY]. */
    internal fun refreshState(hasRefresh: Boolean, renew: Renew?): OwnerGitLoginStatus.Refresh = when {
        !hasRefresh -> OwnerGitLoginStatus.Refresh.MISSING
        renew == Renew.RENEWED -> OwnerGitLoginStatus.Refresh.RENEWED
        renew == Renew.PENDING -> OwnerGitLoginStatus.Refresh.PENDING
        renew == Renew.REFUSED -> OwnerGitLoginStatus.Refresh.REFUSED
        else -> OwnerGitLoginStatus.Refresh.READY
    }

    /** Adds the non-secret sign-in facts to `git status` when an app sign-in is saved; an unreadable store adds nothing. */
    private fun JSONObject.putSignInFacts(ctx: Context, renew: Renew?): JSONObject = apply {
        val state = runCatching { prefs(ctx) }.getOrNull() ?: return@apply
        val token = state.getString("token", null).orEmpty()
        val credential = when {
            token.isEmpty() -> OwnerGitLoginStatus.Credential.NONE
            tokenPattern.matches(token) -> OwnerGitLoginStatus.Credential.PAT
            GitHubOwnerAuth.isUserToken(token) -> OwnerGitLoginStatus.Credential.APP_USER
            else -> OwnerGitLoginStatus.Credential.UNKNOWN
        }
        val hasRefresh = state.getString(REFRESH, null) != null
        val facts = OwnerGitLoginStatus.facts(credential, hasRefresh, state.getLong("expires", 0),
            state.getLong(REFRESH_EXPIRES, 0), state.getLong(RENEWED_AT, 0), refreshState(hasRefresh, renew))
        for (key in facts.keys()) put(key, facts.get(key))
    }

    private fun createSystemCa(ca: File) = SystemCaBundle.write(ca)
}
