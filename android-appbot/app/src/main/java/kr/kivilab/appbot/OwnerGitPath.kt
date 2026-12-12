package kr.kivilab.appbot

internal object OwnerGitPath {
    // Aligned with the existing 1 MiB MCP request/body limit. Per-file on-disk reads are bounded.
    const val TEXT_BYTE_LIMIT = 1_048_576

    fun valid(path: String): Boolean {
        if (path.toByteArray(Charsets.UTF_8).size !in 1..1024 ||
            path.any { it.code < 32 || it.code == 127 || it.code == 92 }) return false
        return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." &&
            !it.equals(".git", ignoreCase = true) && it.toByteArray(Charsets.UTF_8).size <= 255 }
    }
}
