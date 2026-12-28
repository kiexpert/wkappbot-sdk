package kr.kivilab.appbot

import java.security.MessageDigest

/** Typed ref names, not Git revision expressions, refspecs, paths or options. */
internal object OwnerGitBranch {
    fun valid(name: String): Boolean {
        if (name.toByteArray(Charsets.UTF_8).size !in 1..200 || name.startsWith("-") || name == "@" ||
            name.contains("..") || name.contains("@{") || name.endsWith(".") ||
            name.any { it.code < 33 || it.code == 127 || it in "~^:?*[\\" }) return false
        return name.split('/').all { it.isNotEmpty() && !it.startsWith(".") && !it.endsWith(".lock") }
    }

    fun stored(value: String?, exact: Boolean): String? {
        if (value == null) return null
        // Read old enrollments unchanged; do not quietly redirect their existing checkouts.
        val name = if (exact) value else "appbot-test/$value"
        return name.takeIf(::valid)
    }

    fun storageKey(name: String): String = MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
