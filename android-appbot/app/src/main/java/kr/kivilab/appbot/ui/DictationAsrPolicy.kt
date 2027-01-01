package kr.kivilab.appbot.ui

/**
 * Offline dictation recognizer policy for the shipped service path.
 *
 * Owner direction (2027-01-01, final): dictation is wkhush whisper-token acoustic output only.
 * Accuracy is decided by the wkhush acoustic engine alone; a wrong letter happens only when the
 * pronunciation itself was wrong. No external sentence / ASR / language model / LLM / context
 * guesser / auto-corrector may be switched on, override, arbitrate or post-process a wkhush
 * result. The earlier `external_asr_opt_in` experiment is removed from the shipped path:
 *
 *  - no whisper.cpp model/context, final decode, lexical probe or live prefix preview;
 *  - no whole-clip SenseVoice or streaming Zipformer live text;
 *  - no hybrid fusion (#1781) between them;
 *  - any legacy stored value (SharedPreferences key `external_asr_opt_in`, JSON or MCP argument)
 *    is ignored fail-closed — [externalAsrActive] is false for every input.
 *
 * Only the non-ASR acoustic path runs: Silero VAD boundaries (a voice activity detector, not a
 * recognizer; its probability is recorded as a metric only and never gates token/syllable
 * collection), the non-linguistic live acoustic glyphs, and the wkhush capture tracker
 * (native) -> Rank15 codes -> local observation store. Speaker / instrument / score (pitch)
 * prints are separate analyses and are explicitly allowed beside this path.
 *
 * The wkhush -> Hangul sentence decoder is not wired yet (Phase 2), so the shipped path
 * archives no sentence text instead of pretending another model's text is a wkhush result.
 */
internal object DictationAsrPolicy {
    /** Stable, text-free shipped mode name published as `dictation_status` `asr_mode`. */
    const val WIRE_NAME = "wkhush_only"

    /** Pinned sizes, kept here as plain numbers so the policy stays pure-JVM testable. */
    const val VAD_MODEL_BYTES = 885_098L
    const val WHISPER_ASR_MODEL_BYTES = 190_085_487L

    /**
     * Fail-closed answer for every activation attempt. [legacyOptIn] / [legacyMode] stand for
     * old stored settings (e.g. `external_asr_opt_in=true`) and are deliberately ignored:
     * external ASR is never active on the shipped dictation path.
     */
    @Suppress("UNUSED_PARAMETER")
    fun externalAsrActive(legacyOptIn: Boolean = false, legacyMode: String? = null): Boolean = false

    /** The pinned whisper.cpp ASR model is never needed or opened on the shipped path. */
    fun needsWhisperAsrModel(): Boolean = false

    /**
     * Silero VAD is a non-ASR voice activity detector used for utterance boundaries and the live
     * glyph; it is the only model the shipped dictation download needs. (It still ships inside
     * the wk_dictation_whisper native library; splitting that library out is Phase 2.)
     */
    fun needsVadModel(): Boolean = true

    /** Startup download size in whole MB: the Silero VAD detector alone. */
    val downloadMegabytes: Long get() = ((VAD_MODEL_BYTES + 999_999) / 1_000_000)
}
