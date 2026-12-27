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
        ROUTE_SESSION_MISMATCH(false), ROUTE_CONFIGURATION_CHANGED(false), ROUTE_DEVICE_INVALID(false), ROUTE_DEVICE_CONFLICT(false),
        OPEN_MIN_BUFFER(false), OPEN_MIN_BUFFER_BAD_VALUE(false), OPEN_BUILD(false), OPEN_START(false), READ_ERROR(false), READ_COUNT(false),
        DUPLICATE_CHANNELS(false), PREFERRED_DEVICE_REJECTED(false), PREFERRED_ROUTE_MISMATCH(false), OPEN_SECURITY(false)
    }
    sealed interface Probe {
        data class Ready(val route: DirectRoute) : Probe
        data class Rejected(val reason: Failure) : Probe
    }

    /** A failed source may justify a distinct, supported request, never relaxed admission.
     * Stop alternate attempts on silencing, revocation, route contradictions or permission errors. */
    fun mayTryAlternate(reason: Failure) = reason in setOf(Failure.UNAVAILABLE, Failure.CONFIGURATION_NULL,
        Failure.ROUTED_DEVICE_NULL, Failure.MICROPHONES_EMPTY, Failure.METADATA_IO, Failure.FORMAT, Failure.MAPPING,
        Failure.OPEN_MIN_BUFFER, Failure.OPEN_MIN_BUFFER_BAD_VALUE, Failure.OPEN_BUILD, Failure.OPEN_START)
    /** Android documents VOICE_RECOGNITION as the non-raw alternative when
     * UNPROCESSED is unsupported. This is a fresh request only: all route,
     * format, DIRECT mapping and sample evidence checks remain unchanged. */
    fun mayTryVoiceRecognition(rawSupport: RawSourceSupport?, reason: Failure): Boolean =
        rawSupport != null && rawSupport != RawSourceSupport.SUPPORTED && mayTryAlternate(reason)
    /** A preferred built-in input must not replace a known incompatible current route. */
    fun mayPreferBuiltIn(reason: Failure) = reason in setOf(Failure.UNAVAILABLE, Failure.CONFIGURATION_NULL,
        Failure.ROUTED_DEVICE_NULL, Failure.OPEN_MIN_BUFFER, Failure.OPEN_MIN_BUFFER_BAD_VALUE,
        Failure.OPEN_BUILD, Failure.OPEN_START)

    enum class RawSourceSupport { SUPPORTED, UNSUPPORTED, UNKNOWN }
    enum class FormatKind { PCM16_STEREO_16K, PCM16_STEREO_48K, PCM16_STEREO_OTHER_RATE, OTHER }
    enum class MappingKind { EMPTY, INDEPENDENT_DIRECT, NON_INDEPENDENT, UNAVAILABLE }
    data class StartupDiagnostic(val rawSource: RawSourceSupport, val record: FormatKind,
        val client: FormatKind, val device: FormatKind, val mapping: MappingKind, val detail: Detail? = null)

    /** Channel indices one reported microphone feeds, by mapping kind. No id or description. */
    data class MicShape(val direct: List<Int>, val processed: List<Int>)
    /** Aggregate level figures of the rejected recorder's two channels. No samples are retained. */
    data class Signal(val frames: Int, val identicalPermille: Int, val correlationPermille: Int?,
        val firstRms: Int, val secondRms: Int)
    /** Why the last stereo request was rejected, as counts and flags only. Never grants stereo. */
    data class Detail(val reason: Failure, val probes: Int, val waitedMs: Long, val routedDevice: Boolean,
        val configuredDevice: Boolean, val microphones: Int, val distinctIds: Int, val distinctDescriptions: Int,
        val blankDescriptions: Int, val mics: List<MicShape>, val signal: Signal?, val source: String = "mic",
        val preferredDevice: Boolean = false, val signalSource: String? = null)

    /** At most this many reported microphones are described. */
    private const val MAX_SHAPES = 8
    fun micShapes(mics: List<Mic>): List<MicShape> = mics.take(MAX_SHAPES).map { mic ->
        val (direct, processed) = mic.mapping.partition { it.direct }
        MicShape(direct.map { it.index }, processed.map { it.index })
    }

    /** Running sums over interleaved stereo reads. Samples are read, never stored. */
    class SignalMeter {
        var frames = 0
            private set
        private var same = 0
        private var sa = 0.0; private var sb = 0.0
        private var aa = 0.0; private var bb = 0.0; private var ab = 0.0
        fun observe(interleaved: ShortArray, count: Int) {
            var i = 0
            while (i + 1 < minOf(count, interleaved.size)) {
                val a = interleaved[i].toDouble(); val b = interleaved[i + 1].toDouble()
                if (a == b) same++
                sa += a; sb += b; aa += a * a; bb += b * b; ab += a * b
                frames++
                i += 2
            }
        }
        fun result(): Signal? {
            if (frames == 0) return null
            val va = aa / frames - (sa / frames) * (sa / frames)
            val vb = bb / frames - (sb / frames) * (sb / frames)
            val cov = ab / frames - (sa / frames) * (sb / frames)
            val correlation = if (va > 0.0 && vb > 0.0) (cov / kotlin.math.sqrt(va * vb) * 1000).toInt() else null
            return Signal(frames, (same * 1000L / frames).toInt(), correlation,
                kotlin.math.sqrt(aa / frames).toInt(), kotlin.math.sqrt(bb / frames).toInt())
        }
    }

    /** Startup probes on the Android recorder: one per 20 ms, so about one second in all. */
    const val STARTUP_PROBES = 50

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
    fun awaitStartup(authorized: () -> Boolean, probe: () -> Probe, pause: () -> Unit, attempts: Int = 5): Probe {
        require(attempts in 1..STARTUP_PROBES)
        repeat(attempts) { attempt ->
            if (!authorized()) return Probe.Rejected(Failure.REVOKED)
            val result = probe()
            if (!authorized()) return Probe.Rejected(Failure.REVOKED)
            if (result !is Probe.Rejected || !result.reason.startupUnavailable || attempt == attempts - 1)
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

    /** A categorical digital-channel check, not a physical microphone proof.
     * Sum-only state across fragmented reads: no samples, spectral or speaker features retained.
     * Quiet, constant, or highly correlated but non-identical PCM is inconclusive, not a failure.
     * Exact varying duplicate channels across five consecutive 20ms windows are rejected.
     * Three informative non-collinear windows supplement (never replace) strict DIRECT metadata. */
    class ChannelEvidence {
        enum class State { UNKNOWN, DISTINCT, DUPLICATE }
        var state = State.UNKNOWN
            private set
        private var n = 0
        private var sa = 0L; private var sb = 0L
        private var aa = 0L; private var bb = 0L; private var ab = 0L
        private var identical = true
        private var distinctWindows = 0; private var duplicateWindows = 0
        fun observe(samples: ShortArray, count: Int) {
            require(count in 0..samples.size && count % 2 == 0)
            if (state == State.DUPLICATE) return
            for (at in 0 until count step 2) {
                val a = samples[at].toLong(); val b = samples[at+1].toLong()
                n++; sa+=a; sb+=b; aa+=a*a; bb+=b*b; ab+=a*b
                identical = identical && a == b
                if (n == FRAME) finishWindow()
                if (state == State.DUPLICATE) return
            }
        }
        fun reset() {
            state=State.UNKNOWN; n=0; sa=0; sb=0; aa=0; bb=0; ab=0
            identical=true; distinctWindows=0; duplicateWindows=0
        }
        private fun finishWindow() {
            val va = aa.toDouble()/n - (sa.toDouble()/n)*(sa.toDouble()/n)
            val vb = bb.toDouble()/n - (sb.toDouble()/n)*(sb.toDouble()/n)
            val active = va >= 4096.0 && vb >= 4096.0
            val cov = ab.toDouble()/n - (sa.toDouble()/n)*(sb.toDouble()/n)
            val distinct = active && !identical && kotlin.math.abs(cov) < .999*kotlin.math.sqrt(va*vb)
            duplicateWindows = if (active && identical) duplicateWindows+1 else 0
            distinctWindows = if (distinct) minOf(3,distinctWindows+1) else 0
            if (duplicateWindows >= 5) state = State.DUPLICATE
            else if (distinctWindows >= 3) state = State.DISTINCT
            n=0; sa=0; sb=0; aa=0; bb=0; ab=0; identical=true
        }
    }

    /** Bounded interleaved scratch, wiped for every read. Only logical channel 0 reaches
     * the single existing ASR. This is not proven equivalent to platform mono mixing. */
    class Reader {
        private val scratch = ShortArray(FRAME * 2)
        private val evidence = ChannelEvidence()
        val signalState get() = evidence.state
        var lastFailure: Failure? = null
            private set
        var lastReadError: Int? = null
            private set

        /** Channel 0 over channel 1 of the last read frame, only once the channels proved distinct. */
        var lastBalanceDb: Float? = null
            private set
        /** Both channels' energy behind [lastBalanceDb]; same gate. */
        var lastEnergy: ChannelEnergy? = null
            private set

        fun reset() {
            lastBalanceDb = null; lastEnergy = null
            scratch.fill(0); evidence.reset(); lastFailure=null; lastReadError=null
        }
        // Compatibility for the existing host callers: Android uses the exact Probe overload.
        fun read(out: ShortArray, expected: DirectRoute, current: () -> DirectRoute?,
            authorized: () -> Boolean, pull: (ShortArray, Int) -> Int): Int? =
            readWithProbe(out, expected, {current()?.let { Probe.Ready(it) }
                ?: Probe.Rejected(Failure.ROUTE_CONFIGURATION_CHANGED)}, authorized, pull)

        fun readWithProbe(out: ShortArray, expected: DirectRoute, current: () -> Probe,
            authorized: () -> Boolean, pull: (ShortArray, Int) -> Int): Int? {
            var passed = false
            lastFailure = null; lastReadError = null; lastBalanceDb = null; lastEnergy = null
            fun reject(reason: Failure): Int? { lastFailure = reason; return null }
            fun routeFailure(): Failure? {
                if (!authorized()) return Failure.REVOKED
                return when (val probe = current()) {
                    is Probe.Rejected -> probe.reason
                    is Probe.Ready -> if (probe.route == expected) null else Failure.ROUTE_CONFIGURATION_CHANGED
                }
            }
            try {
                routeFailure()?.let { return reject(it) }
                if (!authorized()) return reject(Failure.REVOKED)
                val limit = minOf(out.size, FRAME) * 2
                val count = pull(scratch, limit)
                if (count < 0) { lastReadError = count; return reject(Failure.READ_ERROR) }
                if (count > limit || count % 2 != 0) return reject(Failure.READ_COUNT)
                routeFailure()?.let { return reject(it) }
                if (!authorized()) return reject(Failure.REVOKED)
                evidence.observe(scratch,count)
                if (signalState == ChannelEvidence.State.DUPLICATE) return reject(Failure.DUPLICATE_CHANNELS)
                val frames = count / 2
                for (i in 0 until frames) out[i] = scratch[2 * i]
                if (signalState == ChannelEvidence.State.DISTINCT) {
                    lastEnergy = ChannelEnergy.of(scratch, count)
                    lastBalanceDb = lastEnergy?.balanceDb()
                }
                passed = authorized()
                return if (passed) frames else reject(Failure.REVOKED)
            } catch (_: RuntimeException) {
                return reject(Failure.READ_ERROR)
            } finally {
                scratch.fill(0)
                if (!passed) out.fill(0)
            }
        }
    }
}
