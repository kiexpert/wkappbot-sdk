package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Phone-side port of the kih .githooks gates. libgit2 runs no hooks, so OwnerGitWorkspace calls this before
 * every write verb (file-write, file-edit, commit, push). FAIL CLOSED: a rule table that is missing or
 * unreadable, or content that cannot be read, refuses the write. Never echoes a matched secret value.
 */
internal class OwnerGitPreflight private constructor(
    private val secrets: List<Pair<String, Regex>>,
) {
    /** null = allowed, otherwise a one-line refusal reason. */
    fun check(verb: String, repository: String?, branch: String?, file: String?, content: ByteArray?): String? {
        when (verb) {
            "file-write", "file-edit", "commit" -> {
                if (file == null || content == null) return "preflight refused: content could not be read for checking"
                scan(file, content)?.let { return it }
            }
        }
        return null
    }

    private fun scan(file: String, bytes: ByteArray): String? {
        val text = String(bytes, Charsets.ISO_8859_1) // byte-transparent: secrets are ASCII
        for ((id, re) in secrets) if (re.containsMatchIn(text)) return "preflight refused: secret-shaped content ($id) in $file"
        return null
    }

    companion object {
        const val ASSET = "owner-git-rules.json"

        fun parse(json: String?): OwnerGitPreflight? = runCatching {
            val o = JSONObject(json ?: return null)
            val s = o.getJSONArray("secretPatterns")
            val secrets = (0 until s.length()).map { s.getJSONObject(it).let { r -> r.getString("id") to Regex(r.getString("regex")) } }
            if (secrets.isEmpty()) return null
            OwnerGitPreflight(secrets)
        }.getOrNull()
    }
}
