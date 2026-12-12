package kr.kivilab.appbot

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Exact owner-enrolled GitHub test repository. No URL, credential or path is accepted from MCP. */
internal object OwnerGitWorkspace {
    private val repositoryPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9](?:[A-Za-z0-9_-]{0,78}[A-Za-z0-9])?")
    private val branchPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,46}[A-Za-z0-9])?")
    private val filePattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,62}[A-Za-z0-9])?[.](md|txt)")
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
        require(repositoryPattern.matches(repository) && branchPattern.matches(branch) &&
            tokenPattern.matches(token)) { "Use owner/repo, a test branch slug, and a fine-grained GitHub token." }
        prefs(ctx).edit().clear().putString("repo", repository).putString("branch", branch)
            .putString("token", token).putString("lease", UUID.randomUUID().toString()).commit()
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
            if (!GitHubOwnerAuth(config).canUse(session.token, repo)) return@synchronized null
            val state = prefs(ctx)
            val sameRepo = state.getLong("githubRepoId", 0L) == repo.id &&
                state.getString("repo", null) == repo.fullName
            val branch = state.getString("branch", null)?.takeIf { sameRepo && branchPattern.matches(it) }
                ?: "owner-${UUID.randomUUID().toString().take(8)}"
            val lease = state.getString("lease", null)?.takeIf { sameRepo } ?: UUID.randomUUID().toString()
            if (!GitHubOwnerAuth.isCurrent(session.issued, session.expires, System.currentTimeMillis())) return@synchronized null
            if (state.edit().clear().putString("repo", repo.fullName).putString("branch", branch)
                    .putString("token", session.token).putString("lease", lease)
                    .putString("githubClient", config.clientId)
                    .putLong("githubRepoId", repo.id).putLong("issued", session.issued)
                    .putLong("expires", session.expires).commit()) "appbot-test/$branch" else null
        }

    fun revoke(ctx: Context): Boolean = synchronized(lock) {
        // Keep only non-secret checkout identity so a future sign-in resumes the same branch.
        prefs(ctx).edit().remove("token").remove("issued").remove("expires").commit()
    }

    /** Always called after the existing Android CLI gate, using a JSON argv list only. */
    fun call(ctx: Context, argv: List<String>): JSONObject = synchronized(lock) {
        fun bad(message: String) = JSONObject().put("ok", false).put("error", message)
        if (!BuildConfig.OWNER_GIT_RELEASE || !loaded) return bad("Native owner Git is not available in this build")
        val verb = argv.getOrNull(1)
        if (verb == "login") return if (argv.size == 2) login(ctx)
            else bad("usage: wkappbot git login (no token, path, or arguments)")
        val operation = when {
            verb == "branch-create" && argv.size == 2 -> 0
            verb == "file-write" && argv.size == 4 -> 1
            verb == "file-edit" && argv.size == 5 -> 2
            verb == "commit" && argv.size == 4 -> 3
            verb == "push" && argv.size == 2 -> 4
            else -> return bad("usage: wkappbot git login | branch-create | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push")
        }
        val file = argv.getOrNull(2)
        val value = argv.getOrNull(3)
        val replace = argv.getOrNull(4)
        if (file != null && !filePattern.matches(file)) return bad("Use a top-level .txt or .md fixture filename")
        if (listOfNotNull(value, replace).any { '\u0000' in it || it.toByteArray(Charsets.UTF_8).size > 8192 })
            return bad("Invalid or oversized text")
        try {
            val state = prefs(ctx)
            val repository = state.getString("repo", null)?.takeIf(repositoryPattern::matches)
                ?: return bad("Run wkappbot git login to enroll a separate test repository")
            val branch = state.getString("branch", null)?.takeIf(branchPattern::matches) ?: return bad("No test branch")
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
                    val enabled = runCatching { GitHubOwnerAuth(config).canUse(token,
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
            val checkout = File(parent, lease)
            if (checkout.canonicalFile != checkout ||
                (checkout.exists() && (File(checkout, ".git").canonicalFile != File(checkout, ".git") ||
                    !File(checkout, ".git").isDirectory))) return bad("Private checkout unavailable")
            val ca = File(parent, "android-system-ca.pem").also { if (!it.exists()) createSystemCa(it) }
            val inputs = arrayOf(checkout.path, url, token, branch,
                ca.path, file, value, replace).map { it?.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val result = try { nativeOperation(operation, inputs) } finally { inputs[2]?.fill(0) }
            val code = result?.substringBefore(':')?.toIntOrNull() ?: 9
            if (code != 0) return bad(when (code) {
                1 -> "Invalid test operation"
                2 -> "Create the private test branch first"
                3 -> "Checkout is not on the enrolled test branch"
                4 -> "Private checkout already exists for this enrollment"
                5 -> "Git HTTPS, TLS trust or credential verification failed"
                6 -> "File missing, not regular, or edit did not match exactly once"
                7 -> "No changes for the selected file"
                8 -> "Remote rejected the test update; no force push was attempted"
                else -> "Native Git operation failed"
            })
            JSONObject().put("ok", true).put("backend", "android-libgit2")
                .put("branch", "appbot-test/$branch").put("operation", verb).apply {
                    if (operation == 3) put("commit", result?.substringAfter(':'))
                }
        } catch (_: Exception) {
            bad("Private Git enrollment or trust store unavailable")
        } catch (_: LinkageError) {
            bad("Native owner Git bridge is not included in this build")
        }
    }

    private fun login(ctx: Context): JSONObject {
        val state = runCatching { prefs(ctx) }.getOrNull()
        val token = runCatching { state?.getString("token", null) }.getOrNull().orEmpty()
        val config = githubSignIn
        val bound = runCatching {
            val repo = state?.getString("repo", "").orEmpty()
            val branch = state?.getString("branch", "").orEmpty()
            val lease = state?.getString("lease", "").orEmpty()
            repositoryPattern.matches(repo) && branchPattern.matches(branch) &&
                UUID.fromString(lease).toString() == lease
        }.getOrDefault(false)
        val enrolled = bound && runCatching {
            tokenPattern.matches(token) || (config != null && GitHubOwnerAuth.isUserToken(token) &&
                state != null && config.clientId == state.getString("githubClient", null) &&
                state.getLong("githubRepoId", 0) in config.repositories &&
                GitHubOwnerAuth.isCurrent(state.getLong("issued", 0), state.getLong("expires", 0),
                    System.currentTimeMillis()))
        }.getOrDefault(false)
        if (enrolled) {
            GitHubOwnerPrompt.clear(ctx)
            return JSONObject().put("ok", true).put("state", "credential_enrolled")
                .put("credentialSource", "app-local-enrollment")
                .put("message", "The enrolled credential will be verified by GitHub when used.")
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
