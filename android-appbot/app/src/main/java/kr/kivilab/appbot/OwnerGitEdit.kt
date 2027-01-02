package kr.kivilab.appbot

/**
 * Why a `wkappbot git file-edit FILE OLD NEW` would fail, told before the native edit runs. The native op answers one
 * message (code 6, "File missing, not regular, or edit did not match exactly once") for three different causes; this
 * says which one so the caller knows whether to write the file first, read it again, or give more context.
 * null means file and match look right and the native edit decides.
 */
internal object OwnerGitEdit {
    fun refusal(file: String, bytes: ByteArray?, old: String): String? {
        if (old.isEmpty()) return "file-edit refused: OLD is empty; give the exact text to replace"
        if (bytes == null) return "file-edit refused: $file is not a file in the checkout; write it first with git file-write"
        val needle = old.toByteArray(Charsets.UTF_8)
        var count = 0
        var from = 0
        while (true) {
            val at = indexOf(bytes, needle, from)
            if (at < 0) break
            count++
            from = at + needle.size
            if (count > 1) break
        }
        return when (count) {
            0 -> "file-edit refused: OLD was not found in $file; read the file again and paste the exact text"
            1 -> null
            else -> "file-edit refused: OLD matches more than once in $file; include more of the surrounding text so it matches exactly once"
        }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return -1
        outer@ for (i in from..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
