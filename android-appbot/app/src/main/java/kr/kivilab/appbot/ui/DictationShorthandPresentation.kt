package kr.kivilab.appbot.ui

/**
 * Owner direction (2027-01-02):
 *  - "스위치는 제거하고 속기외엔 화면에 나오지않게하고 고정폰트 써주삼. 줄전체가 쓸데없이 흔들림"
 *  - "그리고 인식된글자는 속삭토큰 표시 안해도됨"
 *
 * The dictation screen shows the pure shorthand stream only: Hangul text already
 * recognized from whisper-token reading, or the whisper-token (acoustic glyph) shorthand
 * bar of audio not read yet. The bar is the actual glyph characters
 * ("·▁▂▃▄⠁⠃⠇⡇", [GLYPH_ALPHABET]) drawn in the fixed-width monospace style
 * (FontFamily.Monospace, `tnum`, letterSpacing 0), never an encoded text form. Their
 * advance widths are measured on the emulator (`dictation-shorthand-only-screen.md`):
 * the centre dot is narrower than the eight bar/Braille glyphs, so the nine are not all
 * equal width. A glyph outside those nine
 * characters is rejected (null, nothing drawn), the same contract the earlier Base64url
 * acoustic codec had. A recognized part never repeats its token beside it and a
 * still-unconfirmed row shows only that glyph bar. No external-ASR
 * sentence, tentative guess text, review overlay, metric badge, counter, route/queue
 * label or other status phrase is drawn on that screen.
 *
 * UI text is pure wkhush only. External-ASR comparison values belong to the local DB
 * annotation channel (`annot_kind`/`annot_note`, private core) and are never a UI payload.
 */
internal object DictationShorthandPresentation {
    /** Compose `FontFamily.Monospace` (see `dictationMonoStyle` in DictationCompactGuideHeader.kt). */
    const val MONOSPACE_FONT_FAMILY = "Monospace"
    /** Compose `fontFeatureSettings` for tabular figures so updating digits keep their width. */
    const val TABULAR_FIGURES_FEATURE = "tnum"
    /** Newest unread glyphs shown as one shorthand bar: at most 12 glyph characters. */
    const val MAX_TOKEN_GLYPHS = 12
    /**
     * The nine shorthand glyph characters the acoustic stream can produce (block bars, Braille
     * bars, centre dot). Anything else is not shorthand and is rejected instead of drawn.
     */
    const val GLYPH_ALPHABET = "·▁▂▃▄⠁⠃⠇⡇"

    /** One visible shorthand line. [token] is true when [text] is the unread acoustic glyph bar. */
    data class Line(val text: String, val token: Boolean)

    /**
     * Recognized (confirmed) text of a live row only. The tentative part of a preview
     * hypothesis is a guess and is never drawn on the shorthand screen.
     */
    fun recognized(row: DictationLiveRows.Row): String = row.view.stable.trim()

    /**
     * Shorthand glyph bar of the newest unread acoustic glyphs: the actual glyph characters
     * (at most [MAX_TOKEN_GLYPHS]), not a Base64url encoding, or null when this row has no
     * unread glyphs or when the drawn chunk contains a character outside [GLYPH_ALPHABET].
     * Rejecting an unknown character (null -> nothing drawn) keeps the earlier Base64url
     * acoustic codec's contract: it returned null for any character outside the nine glyphs,
     * so an unexpected character never reached the screen. A finished row or an ended source
     * never shows a bar.
     */
    fun unreadToken(row: DictationLiveRows.Row, unassigned: DictationLiveProgress? = null): String? {
        if (row.finished) return null
        // Recognized letters never show a token beside them ("인식된글자는 속삭토큰 표시 안해도됨").
        if (recognized(row).isNotEmpty()) return null
        val ended = DictationLiveRows.SourceState.ENDED
        val source = row.progress?.takeIf { row.sourceState != ended }
            ?: unassigned?.takeIf { row.sourceState != ended }
            ?: return null
        val glyphs = source.shorthand
        if (glyphs.isEmpty()) return null
        val cuts = source.candidateBreaks.filter { it in 1 until glyphs.length }.distinct().sorted()
        val start = cuts.lastOrNull() ?: 0
        val bar = glyphs.substring(start).takeLast(MAX_TOKEN_GLYPHS)
        if (bar.any { it !in GLYPH_ALPHABET }) return null
        return bar
    }

    /**
     * The single visible shorthand line for one live row:
     *  - recognized Hangul text exists -> that text alone (its token is never repeated beside it);
     *  - unread audio only -> the whisper-token glyph bar;
     *  - neither -> null, so no waiting/collecting status placeholder is drawn.
     */
    fun liveLine(row: DictationLiveRows.Row, unassigned: DictationLiveProgress? = null): Line? {
        val text = recognized(row)
        if (text.isNotEmpty()) return Line(text, token = false)
        val token = unreadToken(row, unassigned) ?: return null
        return Line(token, token = true)
    }
}
