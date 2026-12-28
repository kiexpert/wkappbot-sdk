package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Phone-side port of the kih .githooks gates. libgit2 runs no hooks, so OwnerGitWorkspace calls this before
 * every write verb (file-write, file-edit, commit, push). FAIL CLOSED: a rule table that is missing or
 * unreadable, or content that cannot be read, refuses the write. Never echoes a matched secret value.
 */
internal class OwnerGitPreflight private constructor(
    private val secrets: List<Pair<String, Regex>>,
    private val asciiExt: Set<String>,
    private val rejectBom: Boolean,
    private val owner: String,
    private val hosts: Set<String>,
    private val blockedBranches: Set<String>,
    private val evidenceGate: OwnerGitCommitEvidence,
) {
    /** null = allowed, otherwise a one-line refusal reason. */
    fun check(verb: String, repository: String?, branch: String?, file: String?, content: ByteArray?,
              message: String? = null, verifier: OwnerGitCommitEvidence.QuoteVerifier = NO_SKILL_SOURCE): String? {
        when (verb) {
            "file-write", "file-edit", "commit" -> {
                if (file == null || content == null) return "preflight refused: content could not be read for checking"
                scan(file, content)?.let { return it }
                // commit-msg gates (the message is the third argument of `git commit FILE MESSAGE`); a commit with no message cannot be judged
                if (verb == "commit") evidenceGate.check(message ?: return "[commit-evidence] REFUSED: no commit message to check", verifier)?.let { return it }
            }
            "push" -> return pushOwner(repository, branch)
        }
        return null
    }

    private fun scan(file: String, bytes: ByteArray): String? {
        val ext = file.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        if (ext in asciiExt) {
            if (rejectBom && bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
                return "preflight refused: UTF-8 BOM in $file (.$ext must be ASCII, no BOM)"
            if (bytes.any { it < 0 }) return "preflight refused: non-ASCII bytes in $file (.$ext must be pure ASCII)"
        }
        val text = String(bytes, Charsets.ISO_8859_1) // byte-transparent: secrets are ASCII
        for ((id, re) in secrets) if (re.containsMatchIn(text)) return "preflight refused: secret-shaped content ($id) in $file"
        return null
    }

    private fun pushOwner(repository: String?, branch: String?): String? {
        val slug = repository ?: return "preflight refused: repository unknown, cannot verify push owner"
        val parts = slug.split('/')
        if (parts.size != 2 || parts.any { it.isEmpty() }) return "preflight refused: repository unreadable, cannot verify push owner"
        if (!parts[0].equals(owner, ignoreCase = true)) return "preflight refused: pushing to ${parts[0]}, not the owner account"
        if (branch != null && branch in blockedBranches) return "preflight refused: push to $branch is blocked"
        return null
    }

    companion object {
        const val ASSET = "owner-git-rules.json"
        /** The phone has no skill store to read a quote from, so a cited quote cannot be verified: the gate refuses (fail closed). */
        val NO_SKILL_SOURCE = OwnerGitCommitEvidence.QuoteVerifier { _, _ -> null }
        /** HTTPS host the phone pushes to (OwnerGitWorkspace builds https://github.com/<repo>.git). */
        const val PUSH_HOST = "github.com"

        fun parse(json: String?): OwnerGitPreflight? = runCatching {
            val o = JSONObject(json ?: return null)
            val s = o.getJSONArray("secretPatterns")
            val secrets = (0 until s.length()).map { s.getJSONObject(it).let { r -> r.getString("id") to Regex(r.getString("regex")) } }
            if (secrets.isEmpty()) return null
            val a = o.getJSONObject("asciiGate")
            val po = o.getJSONObject("pushOwner")
            val hosts = po.getJSONArray("hosts").let { h -> (0 until h.length()).map { h.getString(it) }.toSet() }
            if (PUSH_HOST !in hosts) return null
            val ext = a.getJSONArray("extensions").let { e -> (0 until e.length()).map { e.getString(it).lowercase() }.toSet() }
            val b = o.getJSONArray("blockedPushBranches").let { e -> (0 until e.length()).map { e.getString(it) }.toSet() }
            OwnerGitPreflight(secrets, ext, a.getBoolean("rejectBom"), po.getString("owner").also { require(it.isNotEmpty()) }, hosts, b,
                OwnerGitCommitEvidence.from(o.getJSONObject("commitEvidence")))
        }.getOrNull()
    }
}
