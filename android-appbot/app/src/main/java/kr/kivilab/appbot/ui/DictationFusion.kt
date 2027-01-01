package kr.kivilab.appbot.ui

/**
 * Pure arbitration between a Whisper final sentence (with the decoder token probabilities of its lexical
 * probe) and the whole-clip SenseVoice text read live for the same utterance.
 *
 * The final Whisper decode overwrites the live words even when its own tokens say it was guessing: on
 * non-word phrases such as "가나다라마바사" the Korean language model turns the sound into an
 * ordinary-looking sentence ("간호다랑어 봐서"). This policy lets a sane SenseVoice live reading replace
 * such a very low confidence final, and otherwise keeps Whisper and offers the live reading only as an
 * alternative beside it in the in-memory review overlay.
 *
 * No I/O, no Android types, no PCM. Thresholds are predeclared heuristics, not calibrated on device
 * audio: the very low line sits below the review doubt line (.55) and below the lowest token geometric
 * mean equivalent of the repository's real clean Korean FLEURS subset (exp(-1.007) = 0.365), so
 * confident ordinary sentences never switch. This module never changes Whisper's decode parameters.
 */
internal object DictationFusion {
    /** Same line as the review canary retry threshold: below this a final is doubtful. */
    const val DOUBT_CONFIDENCE = 0.55
    /** A final whose token geometric mean is below this is "very low" and may give way to live words. */
    const val VERY_LOW_CONFIDENCE = 0.35
    /** Live text must hold at least this share of Hangul syllables among its letters and digits. */
    const val MIN_HANGUL_SHARE = 0.25
    /** Live and Whisper letter lengths must stay within this ratio of each other. */
    const val MIN_LENGTH_RATIO = 0.4
    const val MAX_LENGTH_RATIO = 2.0
    /** At or above this letter similarity the engines agree in substance: Whisper's word spacing stays. */
    const val MAX_SIMILARITY = 0.7
    /** Longest live text accepted as an alternative. */
    const val MAX_ALT_CHARS = 4_000
    /** The whole-clip window recognizer holds at most 8 s per read (LiveWindowAsr.WINDOW); longer audio is stitched across cuts. */
    const val MAX_WINDOW_AUDIO_MS = 8_000L

    private val HANGUL = '\uAC00'..'\uD7A3'

    enum class Outcome {
        /** Whisper final kept: live text was absent, not from the window engine, not distinct, or not sane enough. */
        WHISPER_KEPT,
        /** Whisper final kept under doubt; the disagreeing live text is preserved beside it as alt text. */
        WHISPER_WITH_ALT,
        /** Very low confidence Whisper final replaced by the sane whole-clip SenseVoice text. */
        SENSE_VOICE_USED,
    }

    data class Decision(val outcome: Outcome, val text: String, val altText: String? = null)

    /**
     * Null when there is nothing to compare: no lexical evidence, live words that did not come from the
     * whole-clip window recognizer (SenseVoice), or an empty live text. The caller then leaves the
     * Whisper path unchanged and counts no fusion outcome.
     */
    fun decide(whisper: String, evidence: RetryDecoderEvidence?, live: String?, liveFromWindow: Boolean,
               audioMs: Long): Decision? {
        if (evidence == null || !liveFromWindow) return null
        val liveText = live?.trim().orEmpty()
        if (liveText.isEmpty()) return null
        val whisperText = whisper.trim()
        if (sameLetters(whisperText, liveText)) return Decision(Outcome.WHISPER_KEPT, whisperText)
        val liveSane = soundAlternative(liveText, whisperText, audioMs)
        val veryLow = evidence.geometricMean < VERY_LOW_CONFIDENCE && weakTokenMajority(evidence)
        if (veryLow && liveSane) return Decision(Outcome.SENSE_VOICE_USED, liveText)
        if (evidence.geometricMean < DOUBT_CONFIDENCE && liveSane)
            return Decision(Outcome.WHISPER_WITH_ALT, whisperText, liveText)
        return Decision(Outcome.WHISPER_KEPT, whisperText)
    }

    /** At least half the decoder tokens under .5: the low mean reflects the sentence, not one outlier token. */
    private fun weakTokenMajority(e: RetryDecoderEvidence): Boolean {
        val weak = e.distribution.belowQuarter + e.distribution.quarterToHalf
        return e.tokenCount > 0 && weak.toLong() * 2 >= e.tokenCount
    }

    /** A live reading usable in place of, or beside, the Whisper final. */
    private fun soundAlternative(live: String, whisper: String, audioMs: Long): Boolean {
        if (audioMs !in 1..MAX_WINDOW_AUDIO_MS) return false
        if (live.length > MAX_ALT_CHARS || live.any { it == '\u0000' }) return false
        if (isBracketRemarkOnly(live) || DictationFillerFilter.fillerOnlyLine(live) != null) return false
        if (hasRepeatLoop(live, audioMs)) return false
        val liveLetters = letters(live)
        val whisperLetters = letters(whisper)
        if (liveLetters.isEmpty() || whisperLetters.isEmpty()) return false
        val hangul = liveLetters.count { it in HANGUL }
        if (hangul == 0 || hangul.toDouble() / liveLetters.size < MIN_HANGUL_SHARE) return false
        // Whisper text itself must carry Hangul syllables: English or numeric dictation keeps Whisper.
        if (whisperLetters.none { it in HANGUL }) return false
        val small = minOf(liveLetters.size, whisperLetters.size)
        val large = maxOf(liveLetters.size, whisperLetters.size)
        if (small.toDouble() / large < MIN_LENGTH_RATIO) return false
        if (large.toDouble() / small > MAX_LENGTH_RATIO) return false
        return similarity(liveLetters, whisperLetters) < MAX_SIMILARITY
    }

    /** Letters and digits only, Latin folded to lower case: spacing and punctuation never decide a switch. */
    private fun letters(text: String): List<Char> =
        text.mapNotNull { if (it.isLetterOrDigit()) it.lowercaseChar() else null }

    private fun sameLetters(a: String, b: String): Boolean = letters(a) == letters(b)

    /** 1 - letter edit distance / longer length. */
    private fun similarity(a: List<Char>, b: List<Char>): Double {
        var previous = IntArray(b.size + 1) { it }
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            current[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return 1.0 - previous[b.size].toDouble() / maxOf(a.size, b.size)
    }
}
