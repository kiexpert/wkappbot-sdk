package kr.kivilab.appbot.ui

/**
 * One Whisper final that repeats a single phrase to fill its output. On phone build 2068 (2026-12-31 23:48 KST) a
 * one-second "안녕하세요" came back as "안녕하세요 안녕하세요 안녕하세요" and was archived as one sentence.
 *
 * The engine's own repetition guard fails a result only after 32 tokens (whisper.cpp whisper_full_with_state:
 * result_len > 32 && entropy < entropy_thold), so a short loop passes as a confident sentence: the final decode is
 * greedy with `no_context`, `best_of = 1` and the default temperature fallback, which never re-reads it.
 *
 * [foldRepeatedFinal] folds a whole final that is one phrase repeated three or more times to that phrase once, and
 * only when the repetition is faster than a person can say it: the Hangul syllables of the repeated phrase over the
 * decoded audio must exceed [HUMAN_MAX_SYLLABLES_PER_SECOND]. The phrase is what the owner said and is kept as it is
 * otherwise — said twice or three times on purpose, a phrase with a digit (a number read aloud: "121212", "10 10 10"),
 * a repeat cut in the middle, any word outside the loop, or a missing audio length.
 */
internal data class FinalFold(val text: String, val repeats: Int = 0)

/**
 * Syllables a second a person can say, from 608 real Korean recordings of FLEURS (ko test 382 + dev 226): median 3.47,
 * second fastest 6.0, the fastest 9.29 (39 syllables in 4.2 s). 12 sits 1.29 times above that fastest clip; the phone
 * loop was 15 syllables in 1.0 s. The clip time includes its own silence, so a speaker's own rate is a little higher.
 */
private const val HUMAN_MAX_SYLLABLES_PER_SECOND = 12

/** The folded final ([FinalFold.text]) and how many times the phrase was repeated (0 when the text is kept). */
internal fun foldRepeatedFinal(text: String, audioMs: Long?): FinalFold {
    val trimmed = text.trim()
    val tokens = trimmed.split(WHITESPACE)
    if (tokens.size == 1) {
        val period = repeatedPeriod(trimmed) ?: return FinalFold(text)
        val repeats = trimmed.length / period.length
        return if (plausibleLoop(listOf(period), repeats, audioMs)) FinalFold(period, repeats) else FinalFold(text)
    }
    val count = tokens.size
    if (count < MIN_REPEATS) return FinalFold(text)
    for (block in 1..count / MIN_REPEATS) {
        if (count % block != 0) continue
        if ((block until count).any { core(tokens[it]) != core(tokens[it % block]) }) continue
        // The same phrase as written keeps its punctuation ("안녕하세요."); a differing tail punctuation is dropped.
        val exact = (block until count).all { tokens[it] == tokens[it % block] }
        val phrase = tokens.subList(0, block).map { if (exact) it else core(it) }
        val repeats = count / block
        // The shortest period decides: a word too short to be a phrase is kept, never folded on a longer period.
        return if (plausibleLoop(phrase, repeats, audioMs)) FinalFold(phrase.joinToString(" "), repeats) else FinalFold(text)
    }
    return FinalFold(text)
}

/** The folded text only ([foldRepeatedFinal]). */
internal fun collapseRepeatedFinal(text: String, audioMs: Long?): String = foldRepeatedFinal(text, audioMs).text

/** A loop that repeats a phrase of two or more letters, without a digit, faster than a person can say it. */
private fun plausibleLoop(phrase: List<String>, repeats: Int, audioMs: Long?): Boolean {
    if (audioMs == null || audioMs <= 0) return false
    if (phrase.any { token -> token.any(Char::isDigit) }) return false
    if (phrase.sumOf { it.count(Character::isLetterOrDigit) } < MIN_PHRASE_LETTERS) return false
    val syllables = phrase.sumOf { token -> token.count { it in HANGUL_SYLLABLES } } * repeats
    return syllables.toLong() * 1000L > audioMs * HUMAN_MAX_SYLLABLES_PER_SECOND
}

/** The shortest phrase whose whole-character repetition is [word], or null when [word] is no such loop. */
private fun repeatedPeriod(word: String): String? {
    for (period in 1..word.length / MIN_REPEATS) {
        if (word.length % period != 0) continue
        if ((period until word.length).any { word[it] != word[it % period] }) continue
        return word.substring(0, period)
    }
    return null
}

/** The word without its edge punctuation, so "안녕하세요," and "안녕하세요." count as the same phrase. */
private fun core(token: String): String = token.trim { !it.isLetterOrDigit() }

private val WHITESPACE = Regex("\\s+")
private val HANGUL_SYLLABLES = '\uAC00'..'\uD7A3'
private const val MIN_REPEATS = 3
private const val MIN_PHRASE_LETTERS = 2
