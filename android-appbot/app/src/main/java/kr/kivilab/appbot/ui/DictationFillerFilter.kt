package kr.kivilab.appbot.ui

/**
 * A single-word filler sound ("음", "- 음.", "어어") never starts a line by itself and is never joined to a normal
 * sentence: it starts a filler-only line, and later fillers join that filler line with ", " ("음, 어, 흠").
 * Short replies and commands are always kept as their own normal sentence, and any sentence of more than one word
 * is left as it is. Pure Kotlin, no Android types; display and IME are untouched apart from the archive write.
 */
internal object DictationFillerFilter {
    /** Short replies and commands that are always kept as their own normal sentence. */
    private val KEEP = setOf(
        "네", "예", "아니", "아니요", "응", "해", "고", "ㄱ", "멈춰", "취소", "좋아", "싫어", "오케이", "확인",
    )
    /** One filler syllable alone, or that same syllable repeated ("어어", "음음", "아아"). */
    private val FILLER = Regex("^(음|어|아|그|으|흠)\\1*$")
    /** Edge marks a filler arrives wrapped in: "- 음.", "음...", "~아~". */
    private const val EDGE = "-.,~…!?·ㆍ\"'‘’“”"
    private const val SEPARATOR = ", "
    private const val SEPARATOR_SPLIT = ","

    /** A filler line is extended only while the previous filler line is closer than this... */
    const val MERGE_MAX_GAP_MS = 10_000L
    /** ...and shorter than this many characters (the joined line never exceeds it either). */
    const val MAX_LINE_CHARS = 100

    private fun trimmed(token: String): String = token.trim { it.isWhitespace() || it in EDGE }

    private fun fillerOf(token: String): String? {
        val core = trimmed(token)
        if (core.isEmpty() || core in KEEP) return null
        return core.takeIf { FILLER.matches(it) }
    }

    /** [text] as its filler cores ("- 음." -> ["음"], "음 어" -> ["음", "어"]), or null when any word is not a filler. */
    fun fillerCores(text: String): List<String>? {
        val whole = trimmed(text)
        if (whole.isEmpty()) return null
        val cores = ArrayList<String>()
        for (token in whole.split(Regex("\\s+"))) {
            if (trimmed(token).isEmpty()) continue // a lone mark between words ("- 음.")
            cores.add(fillerOf(token) ?: return null)
        }
        return cores.takeIf { it.isNotEmpty() }
    }

    /** Normalized filler line for a filler-only final ("- 음." -> "음", "음 어" -> "음, 어"), or null when it is not filler-only. */
    fun fillerOnlyLine(text: String): String? = fillerCores(text)?.joinToString(SEPARATOR)

    /** True when [line] is a stored filler-only line ("음" or "음, 어, 흠"), never a normal sentence. */
    fun isFillerLine(line: String): Boolean {
        val parts = line.split(SEPARATOR_SPLIT).map { trimmed(it) }
        return parts.isNotEmpty() && parts.all { part -> fillerOf(part) == part }
    }

    /** The filler line [previous] after [filler] joins it with ", ", or null when a new filler line must start instead:
     * the previous line is from another capture session or is a normal sentence, the gap is too long, or the line is
     * already long enough. */
    fun mergedLine(previous: String, filler: String, gapMs: Long, sameSession: Boolean = true): String? {
        if (!sameSession) return null
        if (gapMs !in 0..MERGE_MAX_GAP_MS) return null
        if (previous.length >= MAX_LINE_CHARS) return null
        if (!isFillerLine(previous)) return null
        val core = fillerOf(filler) ?: return null
        val merged = previous + SEPARATOR + core
        return merged.takeIf { it.length <= MAX_LINE_CHARS }
    }
}
