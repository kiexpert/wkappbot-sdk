package kr.kivilab.appbot

/**
 * Android-free policy for the on-device PCM probe (`media_pcm_probe`).
 *
 * Safety invariants kept here:
 *  - default OFF: only the phone owner's switch in the AppBot app can turn it on; no tool, intent or broadcast can,
 *  - the `media_audio` runtime permission is required before any audio file is opened,
 *  - only a local absolute path or a MediaStore audio id is accepted; URLs and other schemes are refused,
 *  - the probe is read-only: it writes no file, sends nothing over the network and returns aggregate numbers only.
 */
internal object PcmProbePolicy {
    const val TOOL = "media_pcm_probe"
    const val PREFS = "appbot_pcm_probe"
    const val KEY_ENABLED = "enabled"

    const val TARGET_RATE = 16000
    const val MIN_SOURCE_RATE = 8000
    const val MAX_SOURCE_RATE = 192000
    const val MAX_CHANNELS = 2
    const val DEFAULT_MAX_SECONDS = 600
    const val MAX_SECONDS_LIMIT = 7200
    const val MAX_INPUT_BYTES = 512L * 1024L * 1024L
    const val MAX_LIST_LIMIT = 500
    const val DEFAULT_LIST_LIMIT = 100

    /** Wall-clock ceiling for one probe call; a hardware decoder needs a fraction of this. */
    const val MAX_WALL_MS = 180_000L

    class Refusal(val code: String, val message: String)

    fun ownerOff(): Refusal = Refusal("owner_opt_in_off",
        "media_pcm_probe is off. Only the phone owner can turn it on in the AppBot app (고급 설정 > 통화녹음 PCM 분석); no tool can.")

    fun invalidArguments(message: String): Refusal = Refusal("invalid_arguments", message)

    fun permissionRequired(): Refusal = Refusal("permission_required", "call perm_request for: media_audio")

    /** Only an absolute local path without a URL scheme is accepted. */
    fun validatePath(path: String): Refusal? = when {
        path.isBlank() -> invalidArguments("path is empty")
        path.contains("://") -> invalidArguments("only a local file path is accepted; URLs are refused")
        !path.startsWith("/") -> invalidArguments("path must be an absolute local path")
        else -> null
    }

    fun validateId(id: Long): Refusal? = if (id <= 0L) invalidArguments("id must be a positive audio id from list:true") else null

    fun maxSeconds(raw: Any?): Int = when (raw) {
        is Number -> raw.toInt().coerceIn(1, MAX_SECONDS_LIMIT)
        else -> DEFAULT_MAX_SECONDS
    }

    fun listLimit(raw: Any?): Int = when (raw) {
        is Number -> raw.toInt().coerceIn(1, MAX_LIST_LIMIT)
        else -> DEFAULT_LIST_LIMIT
    }
}
