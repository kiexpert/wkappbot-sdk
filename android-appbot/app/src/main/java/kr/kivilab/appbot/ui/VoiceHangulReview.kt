package kr.kivilab.appbot.ui

import java.text.Normalizer

/**
 * Pure, review-only composition for an ordered, acoustically aligned producer.
 * Not an acoustic classifier or a keyboard state machine. The source may be a
 * real mono capture route; it must not claim a speaker ID nobody measured.
 * Never infer an onset or coda from the existing medial-only shortlist.
 * Nothing here can write to an archive or InputConnection.
 */
internal object VoiceHangulReview {
    data class Source(val session: String, val sequence: Long, val spokenAt: Long, val stream: String, val revision: Long, val evidenceGeneration: Long)
    data class Slot(val startMs: Int, val endMs: Int, val ranked: List<String>)
    sealed interface Part {
        val startMs: Int
        val endMs: Int
    }
    data class Syllable(val initial: Slot, val medial: Slot, val coda: Slot) : Part {
        override val startMs get() = initial.startMs
        override val endMs get() = coda.endMs
    }
    /** Exact confirmed non-Hangul literal, not an inferred syllable filler. */
    data class Literal(override val startMs: Int, override val endMs: Int, val confirmedText: String) : Part
    data class Choice(val initial: Int, val medial: Int, val coda: Int)
    data class Selection(val source: Source, val choices: List<Choice>)

    private const val initials = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private const val medials = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private const val finals = "ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"

    private fun canonical(value: String, compat: String, base: Int, allowAbsent: Boolean): String? {
        if (allowAbsent && value.isEmpty()) return "" // explicit no-final candidate only
        val ch = value.singleOrNull() ?: return null
        val index = compat.indexOf(ch)
        if (index >= 0) return (base + index).toChar().toString()
        return value.takeIf { ch.code in base until base + compat.length }
    }

    private fun normalized(slot: Slot, compat: String, base: Int, allowAbsent: Boolean = false): List<String>? {
        if (slot.startMs < 0 || slot.endMs < slot.startMs || slot.ranked.size !in 1..3) return null
        val values = slot.ranked.map { canonical(it, compat, base, allowAbsent) ?: return null }
        if (slot.startMs == slot.endMs && values != listOf("")) return null
        return values.takeIf { it.distinct().size == it.size }
    }

    /**
     * Preview exactly the selected ranked components. No choice is implied:
     * all syllables need three explicit index selections, even a singleton.
     * The returned string is only a candidate for the existing manual review/edit
     * UI; a separate owner confirmation of the whole preview must create an
     * eligible archive revision before the ordinary IME button can insert it.
     * The producer must advance evidenceGeneration on any candidate refresh;
     * the caller must check the active generation before presenting/confirming.
     */
    fun preview(source: Source, spanMs: Int, parts: List<Part>, selection: Selection): String? {
        if (source != selection.source || source.session.isBlank() || source.stream.isBlank() ||
            source.sequence < 0 || source.spokenAt < 0 || source.revision < 0 || source.evidenceGeneration < 0 ||
            spanMs !in 1..18_000 || parts.size !in 1..128 ||
            selection.choices.size != parts.count { it is Syllable } || selection.choices.isEmpty()) return null
        var end = 0
        var syllable = 0
        val result = StringBuilder()
        for (part in parts) {
            if (part.startMs < end || part.endMs <= part.startMs || part.endMs > spanMs) return null
            end = part.endMs
            when (part) {
                is Literal -> {
                    if (part.confirmedText.isEmpty() || part.confirmedText.length > 128 ||
                        part.confirmedText.any { it !in ' '..'~' }) return null
                    result.append(part.confirmedText)
                }
                is Syllable -> {
                    if (part.initial.endMs > part.medial.startMs || part.medial.endMs > part.coda.startMs) return null
                    val initial = normalized(part.initial, initials, 0x1100) ?: return null
                    val medial = normalized(part.medial, medials, 0x1161) ?: return null
                    val coda = normalized(part.coda, finals, 0x11A8, true) ?: return null
                    val choice = selection.choices[syllable++]
                    val l = initial.getOrNull(choice.initial) ?: return null
                    val v = medial.getOrNull(choice.medial) ?: return null
                    val t = coda.getOrNull(choice.coda) ?: return null
                    // Standard Unicode Hangul NFC handles all 19 × 21 × 28 modern syllables.
                    val composed = Normalizer.normalize(l + v + t, Normalizer.Form.NFC)
                    if (composed.length != 1 || composed[0] !in '가'..'힣') return null
                    result.append(composed)
                }
            }
        }
        return result.toString()
    }
}
