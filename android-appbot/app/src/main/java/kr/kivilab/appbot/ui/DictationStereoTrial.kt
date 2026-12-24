package kr.kivilab.appbot.ui

/** Read-only capture negotiation state. The existing owner-authorized microphone
 * session automatically checks verified stereo; there is no separate setting. */
internal object DictationStereoTrial {
    enum class Mode { MONO, TRYING, VERIFIED_STEREO, FALLBACK_MONO, FALLBACK_UNAVAILABLE, FALLBACK_FORMAT, FALLBACK_MAPPING, FALLBACK_SILENCED, FALLBACK_CHANGED }
}
