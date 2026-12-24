package kr.kivilab.appbot.ui

/** Verified logical capture channels, not calibrated physical positions or speaker identities. */
internal object StereoCaptureContract {
    const val RATE = 16_000
    const val FRAME = 320
    data class Channel(val index: Int, val direct: Boolean)
    data class Mic(val id: Int, val description: String, val mapping: List<Channel>)
    data class DirectRoute(val device: Int, val channel0: Int, val channel1: Int,
        val description0: String, val description1: String, val deviceRate: Int = RATE)
    data class Format(val rate: Int, val pcm16: Boolean, val channels: Int)
    enum class Failure(val startupUnavailable: Boolean) {
        UNAVAILABLE(true), CONFIGURATION_NULL(true), ROUTED_DEVICE_NULL(true), MICROPHONES_EMPTY(true),
        METADATA_IO(true), METADATA_RUNTIME(true),
        FORMAT(false), MAPPING(false), SILENCED(false), REVOKED(false),
        ROUTE_SESSION_MISMATCH(false), ROUTE_CONFIGURATION_CHANGED(false), ROUTE_DEVICE_INVALID(false), ROUTE_DEVICE_CONFLICT(false)
    }
    sealed interface Probe {
        data class Ready(val route: DirectRoute) : Probe
        data class Rejected(val reason: Failure) : Probe
    }

    enum class RawSourceSupport { SUPPORTED, UNSUPPORTED, UNKNOWN }
    enum class FormatKind { PCM16_STEREO_16K, PCM16_STEREO_48K, PCM16_STEREO_OTHER_RATE, OTHER }
    enum class MappingKind { EMPTY, INDEPENDENT_DIRECT, NON_INDEPENDENT, UNAVAILABLE }
    data class StartupDiagnostic(val rawSource: RawSourceSupport, val record: FormatKind,
        val client: FormatKind, val device: FormatKind, val mapping: MappingKind)

    fun rawSupport(property: String?): RawSourceSupport = when (property) {
        "true" -> RawSourceSupport.SUPPORTED
        "false" -> RawSourceSupport.UNSUPPORTED
        else -> RawSourceSupport.UNKNOWN
    }

    fun formatKind(format: Format): FormatKind = when {
        !format.pcm16 || format.channels != 2 -> FormatKind.OTHER
        format.rate == RATE -> FormatKind.PCM16_STEREO_16K
        format.rate == 48_000 -> FormatKind.PCM16_STEREO_48K
        else -> FormatKind.PCM16_STEREO_OTHER_RATE
    }

    fun mappingKind(mics: List<Mic>): MappingKind = when {
        mics.isEmpty() -> MappingKind.EMPTY
        independentChannels(mics) -> MappingKind.INDEPENDENT_DIRECT
        else -> MappingKind.NON_INDEPENDENT
    }

    /** Only after terminal route-null startup rejection; never changes capture admission.
     * A single bounded metadata snapshot has no audio, microphone IDs or descriptions.
     * If the route/configuration changes or consent expires, discard it altogether. */
    inline fun <C : Any> diagnoseRouteNull(
        authorized: () -> Boolean, configuration: () -> C?, routeStillNull: (C) -> Boolean,
        property: () -> String?, record: () -> Format, client: (C) -> Format,
        device: (C) -> Format, microphones: () -> List<Mic>,
    ): StartupDiagnostic? {
        return try {
            if (!authorized()) return null
            val config = configuration() ?: return null
            if (!routeStillNull(config) || configuration() != config || !authorized()) return null
            val raw = try { rawSupport(property()) } catch (_: RuntimeException) { RawSourceSupport.UNKNOWN }
            val recordKind = formatKind(record())
            val clientKind = formatKind(client(config))
            val deviceKind = formatKind(device(config))
            val mapping = try { mappingKind(microphones()) }
                catch (_: java.io.IOException) { MappingKind.UNAVAILABLE }
                catch (_: RuntimeException) { MappingKind.UNAVAILABLE }
            if (!authorized() || configuration() != config || !routeStillNull(config) ||
                configuration() != config || !authorized())
                return null
            StartupDiagnostic(raw, recordKind, clientKind, deviceKind, mapping)
        } catch (_: java.io.IOException) { null }
        catch (_: RuntimeException) { null }
    }

    /** Client samples are exactly the production ASR input format. The hardware may
     * independently provide 48kHz stereo which Android resamples to the 16kHz client.
     * Device-side stereo PCM16 and DIRECT mapping still must be independently verified. */
    fun validFormats(record: Format, client: Format, device: Format): Boolean =
        record.rate == RATE && record.pcm16 && record.channels == 2 &&
            client.rate == RATE && client.pcm16 && client.channels == 2 &&
            device.pcm16 && device.channels == 2 && (device.rate == RATE || device.rate == 48_000)

    data class InputDevice(val id: Int, val isInput: Boolean)
    sealed interface DeviceProbe {
        data class Ready(val id: Int) : DeviceProbe
        data class Rejected(val reason: Failure) : DeviceProbe
    }

    /** AudioRecord.getActiveRecordingConfiguration() belongs to this recorder.
     * The patch-backed AudioRecordingConfiguration.audioDevice is a second public
     * route source only when the primary routedDevice is absent. No cached or
     * preferred-device guess; verify the same session and current configuration
     * around the patch lookup, and reject an inconsistent newly available primary.
     * The primary-present path does not enumerate audio patches. */
    inline fun <C : Any> corroborateDevice(
        config: C, recorderSession: () -> Int, recording: () -> Boolean,
        configSession: (C) -> Int, silenced: (C) -> Boolean,
        routed: () -> InputDevice?, configured: (C) -> InputDevice?, currentConfiguration: () -> C?,
    ): DeviceProbe {
        return try {
            val session = recorderSession()
            if (session <= 0 || configSession(config) != session)
                return DeviceProbe.Rejected(Failure.ROUTE_SESSION_MISMATCH)
            if (!recording()) return DeviceProbe.Rejected(Failure.ROUTE_CONFIGURATION_CHANGED)
            if (silenced(config)) return DeviceProbe.Rejected(Failure.SILENCED)
            val primary = routed()
            if (primary != null) {
                if (!primary.isInput || primary.id <= 0)
                    return DeviceProbe.Rejected(Failure.ROUTE_DEVICE_INVALID)
                return DeviceProbe.Ready(primary.id)
            }
            val patch = configured(config) ?: return DeviceProbe.Rejected(Failure.ROUTED_DEVICE_NULL)
            if (!patch.isInput || patch.id <= 0)
                return DeviceProbe.Rejected(Failure.ROUTE_DEVICE_INVALID)
            // Public equals on Android's immutable configuration includes patch handle,
            // client port/session, formats and silenced state in AOSP API34.
            val current = currentConfiguration()
                ?: return DeviceProbe.Rejected(Failure.ROUTE_CONFIGURATION_CHANGED)
            if (recorderSession() != session || configSession(current) != session)
                return DeviceProbe.Rejected(Failure.ROUTE_SESSION_MISMATCH)
            if (!recording()) return DeviceProbe.Rejected(Failure.ROUTE_CONFIGURATION_CHANGED)
            if (silenced(current)) return DeviceProbe.Rejected(Failure.SILENCED)
            if (current != config) return DeviceProbe.Rejected(Failure.ROUTE_CONFIGURATION_CHANGED)
            val primaryAfter = routed()
            if (primaryAfter != null && (!primaryAfter.isInput || primaryAfter.id <= 0 || primaryAfter.id != patch.id))
                return DeviceProbe.Rejected(Failure.ROUTE_DEVICE_CONFLICT)
            DeviceProbe.Ready(patch.id)
        } catch (_: java.io.IOException) { DeviceProbe.Rejected(Failure.METADATA_IO) }
        catch (_: RuntimeException) { DeviceProbe.Rejected(Failure.METADATA_RUNTIME) }
    }

    /** Exact existing metadata checks, in their existing order. Inline accessors
     * permit deterministic host fixtures without extra hot-path allocations or
     * AudioRecord getter calls. Never disclose the mic values or exception text. */
    inline fun <C : Any> inspectMetadata(
        configuration: () -> C?, routedDevice: (C) -> DeviceProbe, silenced: (C) -> Boolean,
        record: () -> Format, client: (C) -> Format, device: (C) -> Format,
        microphones: () -> List<Mic>,
    ): Probe {
        return try {
            val config = configuration() ?: return Probe.Rejected(Failure.CONFIGURATION_NULL)
            val routed = when (val device = routedDevice(config)) {
                is DeviceProbe.Ready -> device.id
                is DeviceProbe.Rejected -> return Probe.Rejected(device.reason)
            }
            if (silenced(config)) return Probe.Rejected(Failure.SILENCED)
            val recordFormat = record()
            val clientFormat = client(config)
            val deviceFormat = device(config)
            if (!validFormats(recordFormat, clientFormat, deviceFormat)) return Probe.Rejected(Failure.FORMAT)
            val mics = microphones()
            if (mics.isEmpty()) return Probe.Rejected(Failure.MICROPHONES_EMPTY)
            val route = verify(recordFormat.rate, recordFormat.pcm16, recordFormat.channels,
                routed, false, mics, deviceFormat.rate)
            if (route != null) Probe.Ready(route) else Probe.Rejected(Failure.MAPPING)
        } catch (_: java.io.IOException) { Probe.Rejected(Failure.METADATA_IO) }
        catch (_: RuntimeException) { Probe.Rejected(Failure.METADATA_RUNTIME) }
    }

    /** No reads, no second recorder, only worker-owned metadata probes. Only
     * unavailable startup metadata may be retried; explicit format/mapping
     * failure and silenced/revoked routes are never retried. */
    fun awaitStartup(authorized: () -> Boolean, probe: () -> Probe, pause: () -> Unit): Probe {
        repeat(5) { attempt ->
            if (!authorized()) return Probe.Rejected(Failure.REVOKED)
            val result = probe()
            if (!authorized()) return Probe.Rejected(Failure.REVOKED)
            if (result !is Probe.Rejected || !result.reason.startupUnavailable || attempt == 4)
                return result
            pause()
        }
        return Probe.Rejected(Failure.UNAVAILABLE)
    }

    fun verify(rate: Int, pcm16: Boolean, channels: Int, device: Int?, silenced: Boolean,
        mics: List<Mic>, deviceRate: Int = RATE): DirectRoute? {
        if (rate != RATE || !pcm16 || channels != 2 || device == null ||
            device <= 0 || silenced || mics.size != 2 || (deviceRate != RATE && deviceRate != 48_000)) return null
        if (!independentChannels(mics)) return null
        val ordered = mics.sortedBy { it.mapping.single().index }
        return DirectRoute(device, ordered[0].id, ordered[1].id, ordered[0].description, ordered[1].description, deviceRate)
    }

    private fun independentChannels(mics: List<Mic>): Boolean {
        if (mics.size != 2 || mics.any { it.id <= 0 || it.description.isBlank() || it.mapping.size != 1 ||
                !it.mapping.single().direct || it.mapping.single().index !in 0..1 }) return false
        return mics[0].id != mics[1].id && mics[0].description != mics[1].description &&
            mics[0].mapping.single().index != mics[1].mapping.single().index
    }

    /** Always negotiate at fresh authorized session startup. No separate mode
     * toggle and never two active recorders: close the invalid candidate first. */
    fun <T : Any> open(stereo: () -> T?, verify: (T) -> DirectRoute?,
        close: (T) -> Unit, mono: () -> T?, authorized: () -> Boolean = { true }): Pair<T, DirectRoute?>? {
        if (!authorized()) return null
        val candidate = stereo()
        if (candidate != null) {
            var handedOff = false
            try {
                val route = try { verify(candidate) } catch (_: RuntimeException) { null }
                if (route != null && authorized()) {
                    handedOff = true
                    return candidate to route
                }
            } finally {
                if (!handedOff) close(candidate)
            }
        }
        if (!authorized()) return null
        return mono()?.let { it to null }
    }

    /** Bounded interleaved scratch, wiped for every read. Only logical channel 0 reaches
     * the single existing ASR. This is not proven equivalent to platform mono mixing. */
    class Reader {
        private val scratch = ShortArray(FRAME * 2)
        fun read(out: ShortArray, expected: DirectRoute, current: () -> DirectRoute?,
            authorized: () -> Boolean, pull: (ShortArray, Int) -> Int): Int? {
            var passed = false
            try {
                if (!authorized() || current() != expected || !authorized()) return null
                val limit = minOf(out.size, FRAME) * 2
                val count = pull(scratch, limit)
                if (count < 0 || count > limit || count % 2 != 0 ||
                    !authorized() || current() != expected || !authorized()) return null
                val frames = count / 2
                for (i in 0 until frames) out[i] = scratch[2 * i]
                passed = authorized()
                return frames.takeIf { passed }
            } catch (_: RuntimeException) {
                return null
            } finally {
                scratch.fill(0)
                if (!passed) out.fill(0)
            }
        }
    }
}
