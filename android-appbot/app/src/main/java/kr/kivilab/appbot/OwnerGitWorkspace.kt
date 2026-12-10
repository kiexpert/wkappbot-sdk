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
        prefs(ctx).edit().putString("repo", repository).putString("branch", branch)
            .putString("token", token).putString("lease", UUID.randomUUID().toString()).commit()
    }

    fun revoke(ctx: Context): Boolean = synchronized(lock) { prefs(ctx).edit().clear().commit() }

    /** Always called after the existing Android CLI gate, using a JSON argv list only. */
    fun call(ctx: Context, argv: List<String>): JSONObject = synchronized(lock) {
        fun bad(message: String) = JSONObject().put("ok", false).put("error", message)
        if (!BuildConfig.OWNER_GIT_RELEASE || !loaded) return bad("Native owner Git is not available in this build")
        val verb = argv.getOrNull(1)
        val operation = when {
            verb == "branch-create" && argv.size == 2 -> 0
            verb == "file-write" && argv.size == 4 -> 1
            verb == "file-edit" && argv.size == 5 -> 2
            verb == "commit" && argv.size == 4 -> 3
            verb == "push" && argv.size == 2 -> 4
            else -> return bad("usage: wkappbot git branch-create | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push")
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
                ?: return bad("Owner must enroll a separate test repository in Android settings")
            val branch = state.getString("branch", null)?.takeIf(branchPattern::matches) ?: return bad("No test branch")
            val token = state.getString("token", null)?.takeIf(tokenPattern::matches) ?: return bad("No credential")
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
