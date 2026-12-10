package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject
import java.io.File

/** A debug-only bridge over the already-guarded CLI. No action accepts a caller path or URL. */
internal object EmbeddedGitPilot {
    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary("wk_git_android")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun read(path: String, verb: Int): ByteArray?

    fun call(ctx: Context, argv: List<String>): JSONObject {
        if (!DeviceChecks.isDebugBuild(ctx)) return problem("Android built-in Git is not enabled in this build")
        val verb = when (argv) {
            listOf("git", "status") -> 0
            listOf("git", "log") -> 1
            listOf("git", "diff") -> 2
            else -> return problem("usage: wkappbot git status|log|diff (no arguments)")
        }
        if (!loaded) return problem("Android built-in Git pilot library not packaged")
        return try {
            // noBackupFilesDir is not a SAF grant, shared storage, or the shell workspace.
            // Only CI seeds a trusted synthetic checkout here; arbitrary imports are not supported.
            val privateRoot = ctx.noBackupFilesDir.canonicalFile
            val repo = File(privateRoot, "embedded-git-pilot/fixture")
            val dotGit = File(repo, ".git")
            if (!repo.isDirectory || !dotGit.isDirectory ||
                repo.canonicalFile != repo || dotGit.canonicalFile != dotGit) {
                return problem("No trusted Android Git pilot fixture")
            }
            val output = read(repo.path, verb) ?: return problem("Native Git read failed or exceeded its output limit")
            JSONObject().put("ok", true).put("backend", "android-libgit2")
                .put("output", output.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            problem("Android built-in Git fixture unavailable")
        } catch (_: LinkageError) {
            problem("Android built-in Git bridge unavailable")
        }
    }

    private fun problem(error: String) = JSONObject().put("ok", false).put("error", error)
}
