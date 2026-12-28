package kr.kivilab.appbot

import android.content.Context
import java.io.File

/**
 * Where the owner device flow and the GitHub API are reached. A release build is hard-wired to github.com: nothing on the device can
 * redirect it. A DEBUGGABLE build (CI emulator, never a signed release) may read one loopback override from files/github-base, so a fake
 * device-flow server reached through `adb reverse` can stand in for GitHub. Only http(s)://127.0.0.1 or localhost URLs are accepted.
 */
internal data class GitHubEndpoints(val web: String, val api: String) {
    val verifyUrl: String get() = "$web/login/device"

    companion object {
        val DEFAULT = GitHubEndpoints("https://github.com", "https://api.github.com")
        private val LOOPBACK = Regex("http://(127\\.0\\.0\\.1|localhost):[0-9]{2,5}")

        /** The endpoints for a build: [override] (the file's text) counts only when [debuggable] and it is a bare loopback origin. */
        fun resolve(debuggable: Boolean, override: String?): GitHubEndpoints {
            val base = override?.trim()?.trimEnd('/') ?: return DEFAULT
            if (!debuggable || !LOOPBACK.matches(base)) return DEFAULT
            return GitHubEndpoints(base, base)
        }

        fun current(ctx: Context): GitHubEndpoints {
            val debuggable = (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            if (!debuggable) return DEFAULT
            val text = runCatching { File(ctx.filesDir, "github-base").takeIf { it.isFile && it.length() < 256 }?.readText() }.getOrNull()
            return resolve(debuggable, text)
        }
    }
}
