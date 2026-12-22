package kr.kivilab.appbot

/**
 * Port of kih .githooks/lib/commit-evidence.sh (owner 2026-10-22). A paragraph of the commit message that CLAIMS a result (live, passed, proven,
 * RESULT, REFUSED, landed, works, verified) must carry evidence lines in ONE form: `wkappbot skill read SKILL-ID --keep 'QUOTE'`, and every
 * QUOTE must occur verbatim in that skill. Skill auto-commits ("skill edit" anywhere in line 1, or a "chore(skill):" prefix) pass at once.
 * The claim words, exemptions and the evidence pattern come from the rule table (owner-git-rules.json), not from this file.
 * FAIL CLOSED: a quote that cannot be checked (no skill source, verifier returns null) refuses the commit.
 */
internal class OwnerGitCommitEvidence(
    private val claim: Regex,
    private val evidence: Regex,
    private val evidencePrefix: String,
    private val exemptContains: List<String>,
    private val exemptStartsWith: List<String>,
) {
    /** true = the quote occurs in the skill, false = it does not, null = cannot be checked here. */
    fun interface QuoteVerifier { fun verify(skillId: String, quote: String): Boolean? }

    /** null = allowed, else one refusal line that names the gate. */
    fun check(message: String, verifier: QuoteVerifier): String? {
        val lines = message.lines().filterNot { it.startsWith("#") }
        val first = lines.firstOrNull { it.isNotBlank() } ?: return null
        if (exemptContains.any { first.contains(it) } || exemptStartsWith.any { first.startsWith(it) }) return null
        // paragraphs: runs of lines separated by an empty line (awk RS="" splits on empty lines only)
        val paragraphs = mutableListOf<List<String>>()
        var cur = mutableListOf<String>()
        for (l in lines) { if (l.isEmpty()) { if (cur.isNotEmpty()) paragraphs += cur; cur = mutableListOf() } else cur += l }
        if (cur.isNotEmpty()) paragraphs += cur
        paragraphs.forEachIndexed { i, para ->
            // evidence lines are not scanned for claims: skill ids such as proto-to-live-wiring contain claim words
            if (para.filterNot { it.startsWith(evidencePrefix) }.none { claim.containsMatchIn(it) }) return@forEachIndexed
            var found = 0
            var refused = false
            for (l in para) {
                val m = evidence.find(l) ?: continue
                found++
                if (verifier.verify(m.groupValues[1], m.groupValues[2]) != true) refused = true
            }
            if (found == 0 || refused) return "[commit-evidence] REFUSED: paragraph ${i + 1} claims a result without a verified skill quote. " +
                "Write: wkappbot skill read SKILL-ID --keep 'QUOTE' with a quote copied from that skill."
        }
        return null
    }

    companion object {
        fun from(o: org.json.JSONObject): OwnerGitCommitEvidence {
            val words = o.getJSONArray("claimWords").let { a -> (0 until a.length()).map { a.getString(it) } }
            require(words.isNotEmpty())
            val ex = o.getJSONObject("exemptFirstLines")
            fun list(k: String) = ex.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) } }
            return OwnerGitCommitEvidence(
                Regex("\\b(?:" + words.joinToString("|") { Regex.escape(it) } + ")\\b", RegexOption.IGNORE_CASE),
                Regex(o.getString("evidenceRegex")), o.getString("evidenceLinePrefix"), list("contains"), list("startsWith"))
        }
    }
}
