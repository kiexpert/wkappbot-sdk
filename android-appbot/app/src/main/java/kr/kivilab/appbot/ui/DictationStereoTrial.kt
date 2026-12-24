package kr.kivilab.appbot.ui

/** Read-only capture negotiation state. The existing owner-authorized microphone
 * session automatically checks verified stereo; there is no separate setting. */
internal object DictationStereoTrial {
    enum class Mode { MONO, TRYING, VERIFIED_STEREO, FALLBACK_MONO, FALLBACK_UNAVAILABLE, FALLBACK_CONFIGURATION_NULL, FALLBACK_ROUTED_DEVICE_NULL,
        FALLBACK_MICROPHONES_EMPTY, FALLBACK_METADATA_IO, FALLBACK_METADATA_RUNTIME, FALLBACK_ROUTE_SESSION_MISMATCH,
        FALLBACK_ROUTE_CONFIGURATION_CHANGED, FALLBACK_ROUTE_DEVICE_INVALID, FALLBACK_ROUTE_DEVICE_CONFLICT, FALLBACK_FORMAT, FALLBACK_MAPPING, FALLBACK_SILENCED, FALLBACK_CHANGED }

    // Only fixed categories leave the capture worker. This is the last startup
    // probe result, not a device identity or a speculative reason for an old run.
    fun fallbackFor(reason: StereoCaptureContract.Failure): Mode = when (reason) {
        StereoCaptureContract.Failure.UNAVAILABLE -> Mode.FALLBACK_UNAVAILABLE
        StereoCaptureContract.Failure.CONFIGURATION_NULL -> Mode.FALLBACK_CONFIGURATION_NULL
        StereoCaptureContract.Failure.ROUTED_DEVICE_NULL -> Mode.FALLBACK_ROUTED_DEVICE_NULL
        StereoCaptureContract.Failure.MICROPHONES_EMPTY -> Mode.FALLBACK_MICROPHONES_EMPTY
        StereoCaptureContract.Failure.METADATA_IO -> Mode.FALLBACK_METADATA_IO
        StereoCaptureContract.Failure.METADATA_RUNTIME -> Mode.FALLBACK_METADATA_RUNTIME
        StereoCaptureContract.Failure.FORMAT -> Mode.FALLBACK_FORMAT
        StereoCaptureContract.Failure.MAPPING -> Mode.FALLBACK_MAPPING
        StereoCaptureContract.Failure.SILENCED -> Mode.FALLBACK_SILENCED
        StereoCaptureContract.Failure.REVOKED -> Mode.FALLBACK_MONO
        StereoCaptureContract.Failure.ROUTE_SESSION_MISMATCH -> Mode.FALLBACK_ROUTE_SESSION_MISMATCH
        StereoCaptureContract.Failure.ROUTE_CONFIGURATION_CHANGED -> Mode.FALLBACK_ROUTE_CONFIGURATION_CHANGED
        StereoCaptureContract.Failure.ROUTE_DEVICE_INVALID -> Mode.FALLBACK_ROUTE_DEVICE_INVALID
        StereoCaptureContract.Failure.ROUTE_DEVICE_CONFLICT -> Mode.FALLBACK_ROUTE_DEVICE_CONFLICT
    }
}
