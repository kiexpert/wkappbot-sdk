package kr.kivilab.appbot.ui

/**
 * Which recognizer serves offline dictation in a capture session.
 *
 * Owner direction: accuracy is decided by the wkhush whisper-token (acoustic) engine alone;
 * a wrong letter happens only when the pronunciation itself was wrong. No external sentence /
 * ASR / language model may override, arbitrate or post-process a wkhush result on the default
 * path. So the default mode is [Mode.WKHUSH_ONLY]:
 *
 *  - no whisper.cpp model/context, final decode, lexical probe or live prefix preview;
 *  - no whole-clip SenseVoice or streaming Zipformer live text;
 *  - no hybrid fusion (#1781) between them.
 *
 * Only the non-ASR acoustic path runs: Silero VAD boundaries (a voice activity detector, not a
 * recognizer), the non-linguistic live acoustic glyphs, and the wkhush capture tracker
 * (native) -> Rank15 codes -> local observation store. Speaker / instrument / score prints are
 * separate analyses and are explicitly allowed beside this path.
 *
 * [Mode.EXTERNAL_ASR_OPT_IN] is an explicit, default-OFF owner opt-in that restores the earlier
 * external sentence-model path (Whisper final + SenseVoice/Zipformer live text + fusion) as a
 * clearly separate text mode. It never fuses into or rewrites wkhush acoustic tokens.
 * The wkhush -> Hangul sentence decoder is not wired yet (Phase 2), so the wkhush-only default
 * archives no sentence text instead of pretending another model's text is a wkhush result.
 */
internal object DictationAsrPolicy {
    enum class Mode(val externalSentenceModels: Boolean) {
        WKHUSH_ONLY(false),
        EXTERNAL_ASR_OPT_IN(true),
    }

    /** Default is wkhush-only; only an explicit owner opt-in opens the external sentence models. */
    fun mode(externalOptIn: Boolean): Mode = if (externalOptIn) Mode.EXTERNAL_ASR_OPT_IN else Mode.WKHUSH_ONLY

    /** True only in the explicit opt-in: opens the whisper.cpp session, final decode, lexical probe and prefix preview. */
    fun opensWhisperFinal(mode: Mode): Boolean = mode.externalSentenceModels

    /** True only in the explicit opt-in: loads SenseVoice / streaming Zipformer live word engines. */
    fun loadsExternalLiveText(mode: Mode): Boolean = mode.externalSentenceModels

    /** True only in the explicit opt-in: keeps the Whisper review overlay and its lexical-probe canary. */
    fun keepsWhisperReview(mode: Mode): Boolean = mode.externalSentenceModels

    /** The pinned whisper.cpp multilingual model is needed only by the explicit opt-in; the default never opens it. */
    fun needsWhisperAsrModel(mode: Mode): Boolean = mode.externalSentenceModels

    /**
     * Silero VAD is a non-ASR voice activity detector used for utterance boundaries and the live
     * glyph; every mode keeps it. (It still ships inside the wk_dictation_whisper native library;
     * splitting that library out is Phase 2.)
     */
    @Suppress("UNUSED_PARAMETER")
    fun needsVadModel(mode: Mode): Boolean = true

    /** Stable, text-free name published as `dictation_status` `asr_mode`. */
    fun wireName(mode: Mode): String = when (mode) {
        Mode.WKHUSH_ONLY -> "wkhush_only"
        Mode.EXTERNAL_ASR_OPT_IN -> "external_asr_opt_in"
    }

    /** Pinned sizes, kept here as plain numbers so the policy stays pure-JVM testable. */
    const val VAD_MODEL_BYTES = 885_098L
    const val WHISPER_ASR_MODEL_BYTES = 190_085_487L

    /** Startup download size in whole MB: VAD only by default; whisper.cpp + VAD with the opt-in. */
    fun downloadMegabytes(externalOptIn: Boolean): Long =
        ((if (externalOptIn) WHISPER_ASR_MODEL_BYTES + VAD_MODEL_BYTES else VAD_MODEL_BYTES) + 999_999) / 1_000_000
}
