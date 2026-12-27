package kr.kivilab.appbot.ui

/** Current own-recorder metadata only. No samples, mic IDs, descriptions, app names,
 * global recorder enumeration or routing changes. Fixed bounded fields. */
internal object StereoRejectedDiagnostic {
    enum class Source { MIC, UNPROCESSED, VOICE_RECOGNITION, OTHER, UNKNOWN }
    enum class Presence { PRESENT, ABSENT, UNKNOWN }
    data class Shape(val microphones: Int, val distinctIds: Int, val distinctDescriptions: Int,
        val blankDescriptions: Int, val direct0: Int, val direct1: Int, val otherMappings: Int)
    data class Detail(val rejection: StereoCaptureContract.Failure, val requested: Source,
        val clientSource: Source, val effectiveSource: Source,
        val clientSilenced: Boolean, val primaryRoute: Presence, val configuredRoute: Presence,
        val recordChannels: Int, val clientChannels: Int, val deviceChannels: Int,
        val shape: Shape?)

    fun shape(mics: List<StereoCaptureContract.Mic>): Shape? {
        // Avoid unbounded reporting from an unexpected platform catalog.
        if (mics.size > 32 || mics.any { it.mapping.size > 32 }) return null
        val channels = mics.flatMap { it.mapping }
        return Shape(mics.size, mics.map { it.id }.distinct().size,
            mics.map { it.description }.distinct().size, mics.count { it.description.isBlank() },
            channels.count { it.direct && it.index == 0 }, channels.count { it.direct && it.index == 1 },
            channels.count { !it.direct || it.index !in 0..1 })
    }

    /** Must be the same positive current recording session and unchanged configuration
     * throughout. Silencing is reported, never admitted. No diagnostic can change a rejection. */
    fun <C : Any> inspect(authorized: () -> Boolean, configuration: () -> C?,
        session: () -> Int, configSession: (C) -> Int, recording: () -> Boolean,
        route: (C) -> StereoCaptureContract.DeviceProbe,
        expected: StereoCaptureContract.Failure, probe: () -> StereoCaptureContract.Probe,
        snapshot: (C) -> StereoCaptureContract.StartupDiagnostic): StereoCaptureContract.StartupDiagnostic? =
        try {
            if (!authorized()) null else {
                val c = configuration()
                val id = session()
                if (c == null || id <= 0 || configSession(c) != id || !recording()) null
                else {
                    val before = route(c)
                    if (!authorized() || configuration() != c || probe() != StereoCaptureContract.Probe.Rejected(expected) ||
                        configuration() != c || !authorized()) null
                    else {
                        val value = snapshot(c)
                        val after = configuration()
                        if (!authorized() || after != c || session() != id || !recording() ||
                            configSession(c) != id || route(c) != before || configuration() != c || !authorized() ||
                            probe() != StereoCaptureContract.Probe.Rejected(expected) || configuration() != c || !authorized()) null
                        else value
                    }
                }
            }
        } catch (_: java.io.IOException) { null }
        catch (_: RuntimeException) { null }
}
