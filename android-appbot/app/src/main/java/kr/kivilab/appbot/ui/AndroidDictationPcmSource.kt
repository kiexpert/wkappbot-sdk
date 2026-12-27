package kr.kivilab.appbot.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build

/** Only for an already authorized microphone foreground service. No extra permissions or recording. */
internal class AndroidDictationPcmSource private constructor(
    private var recorder: AudioRecord?,
    private val authorized: () -> Boolean,
    private var direct: StereoCaptureContract.DirectRoute?,
    private val onMode: (DictationStereoTrial.Mode) -> Unit,
) : LocalPcmCapture.Source {
    private val reader = if (direct != null) StereoCaptureContract.Reader() else null
    private var closed = false
    private var pendingFallback = DictationStereoTrial.Mode.FALLBACK_CHANGED
    override var needsRestart = false
        private set
    override val capacitySamples: Int get() = recorder?.bufferSizeInFrames ?: 0

    private var lastReported: DictationStereoTrial.Mode? = null
    private fun report(mode: DictationStereoTrial.Mode) {
        if (lastReported == mode) return
        lastReported = mode
        try { onMode(mode) } catch (_: RuntimeException) {}
    }

    override fun read(buffer: ShortArray): Int {
        val chosen = recorder ?: return AudioRecord.ERROR_INVALID_OPERATION
        if (!authorized() || closed || needsRestart) return AudioRecord.ERROR_INVALID_OPERATION
        val expected = direct ?: return chosen.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
        val frames = reader?.readWithProbe(buffer, expected, { probeDirectRoute(chosen) }, authorized) { pcm, count ->
            chosen.read(pcm, 0, count, AudioRecord.READ_NON_BLOCKING)
        }
        if (frames != null) return frames
        buffer.fill(0)
        if (!authorized()) return AudioRecord.ERROR_INVALID_OPERATION
        // End this route before reopening; LocalPcmCapture returns WAIT, allowing
        // the producer to invalidate the old FIFO/preview before the next tick.
        pendingFallback = when (reader?.lastReadError) {
            AudioRecord.ERROR_BAD_VALUE -> DictationStereoTrial.Mode.FALLBACK_READ_BAD_VALUE
            AudioRecord.ERROR_INVALID_OPERATION -> DictationStereoTrial.Mode.FALLBACK_READ_INVALID_OPERATION
            AudioRecord.ERROR_DEAD_OBJECT -> DictationStereoTrial.Mode.FALLBACK_READ_DEAD_OBJECT
            else -> reader?.lastFailure?.let(DictationStereoTrial::fallbackFor)
                ?: DictationStereoTrial.Mode.FALLBACK_CHANGED
        }
        needsRestart = true
        direct = null
        reader?.reset()
        report(DictationStereoTrial.Mode.TRYING)
        return 0
    }

    override fun frameEnergy(): ChannelEnergy? = if (direct != null) reader?.lastEnergy else null

    override fun frameAccepted() {
        if (direct != null && authorized() && !needsRestart && !closed)
            report(if (reader?.signalState == StereoCaptureContract.ChannelEvidence.State.DISTINCT)
                DictationStereoTrial.Mode.VERIFIED_STEREO else DictationStereoTrial.Mode.CHECKING_CHANNELS)
    }

    override fun restartAfterDiscontinuity(): Boolean {
        if (!needsRestart || closed || !authorized()) return false
        val old = recorder
        recorder = null
        old?.let(::release)
        if (!authorized()) return false
        recorder = openStarted(AudioFormat.CHANNEL_IN_MONO, authorized)
        needsRestart = false
        if (!authorized()) return false
        if (recorder == null) { report(DictationStereoTrial.Mode.MONO_OPEN_FAILED); return false }
        report(pendingFallback)
        return true
    }

    override fun activeDeviceId(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !authorized() || closed || needsRestart) return null
        val active = recorder ?: return null
        val config = active.activeRecordingConfiguration ?: return null
        if (config.isClientSilenced) return null
        // Both mono and stereo need a verified input device for lifecycle
        // admission. A null primary getter may use only the same active,
        // non-silenced recording session's corroborated configuration device.
        // Never admit an unknown, conflicting, or output-only route.
        return (corroborateDevice(active, config) as? StereoCaptureContract.DeviceProbe.Ready)?.id
    }

    override fun close() {
        if (closed) return
        closed = true
        direct = null
        reader?.reset()
        val current = recorder
        recorder = null
        current?.let(::release)
    }

    companion object {
        private fun release(recorder: AudioRecord) {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } catch (_: IllegalStateException) {
                // A disconnected route may already be stopped.
            } finally { recorder.release() }
        }

        private fun corroborateDevice(record: AudioRecord, config: AudioRecordingConfiguration):
            StereoCaptureContract.DeviceProbe =
            StereoCaptureContract.corroborateDevice(
                config = config,
                recorderSession = { record.audioSessionId },
                recording = { record.recordingState == AudioRecord.RECORDSTATE_RECORDING },
                configSession = { it.clientAudioSessionId },
                silenced = { it.isClientSilenced },
                routed = { inputDevice(record.routedDevice) },
                configured = { inputDevice(it.audioDevice) },
                currentConfiguration = { record.activeRecordingConfiguration },
            )

        private fun inputDevice(device: AudioDeviceInfo?): StereoCaptureContract.InputDevice? =
            device?.let { StereoCaptureContract.InputDevice(it.id, it.isSource) }

        private fun probeDirectRoute(record: AudioRecord): StereoCaptureContract.Probe {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
                return StereoCaptureContract.Probe.Rejected(StereoCaptureContract.Failure.UNAVAILABLE)
            return StereoCaptureContract.inspectMetadata(
                configuration = { record.activeRecordingConfiguration },
                routedDevice = { corroborateDevice(record, it) },
                silenced = { it.isClientSilenced },
                record = { format(record.format) },
                client = { format(it.clientFormat) },
                device = { format(it.format) },
                microphones = { microphones(record) },
            )
        }

        private fun format(value: AudioFormat) = StereoCaptureContract.Format(value.sampleRate,
            value.encoding == AudioFormat.ENCODING_PCM_16BIT, value.channelCount)

        private fun microphones(record: AudioRecord) = record.activeMicrophones.map { mic ->
            StereoCaptureContract.Mic(mic.id, mic.description, mic.channelMapping.map {
                StereoCaptureContract.Channel(it.first, it.second == MicrophoneInfo.CHANNEL_MAPPING_DIRECT)
            })
        }

        /** One nonblocking pull of a not-yet-admitted stereo recorder: counted, then wiped at once. */
        private fun drain(record: AudioRecord, scratch: ShortArray, meter: StereoCaptureContract.SignalMeter) {
            try {
                val count = record.read(scratch, 0, scratch.size, AudioRecord.READ_NON_BLOCKING)
                if (count > 0) meter.observe(scratch, count)
            } finally { scratch.fill(0) }
        }

        /** Counts and flags about a rejected stereo recorder, for the owner's status readback. Admits nothing. */
        private fun describeRejected(context: Context, record: AudioRecord, authorized: () -> Boolean,
            reason: StereoCaptureContract.Failure, probes: Int, startedAt: Long,
            meter: StereoCaptureContract.SignalMeter, audioSource: Int, preferred: Boolean): StereoCaptureContract.StartupDiagnostic? {
            val waited = (System.nanoTime() - startedAt) / 1_000_000
            val scratch = ShortArray(StereoCaptureContract.FRAME * 2)
            var pulls = 0
            // Up to half a second more, only to see whether the two channels differ at all. Once per process: it delays
            // the mono recorder, so later starts report what the startup waits already read.
            val memory = StereoStartupMemory.process
            val sampling = memory.claimSample()
            while (sampling && authorized() && meter.frames < StereoCaptureContract.RATE / 2 && pulls++ < 25) {
                drain(record, scratch, meter)
                Thread.sleep(20)
            }
            val source = when (audioSource) {
                MediaRecorder.AudioSource.MIC -> "mic"
                MediaRecorder.AudioSource.UNPROCESSED -> "unprocessed"
                else -> "voice_recognition"
            }
            val measured = meter.result()
            if (sampling && measured != null) memory.keep(StereoStartupMemory.Sample(measured, source))
            // With nothing read this time, report the process's one sample and name the source it came from.
            val shown = measured?.let { StereoStartupMemory.Sample(it, source) } ?: memory.kept()
            val base = StereoCaptureContract.diagnoseRouteNull(
                authorized, { record.activeRecordingConfiguration },
                {
                    reason != StereoCaptureContract.Failure.ROUTED_DEVICE_NULL ||
                        corroborateDevice(record, it) == StereoCaptureContract.DeviceProbe.Rejected(
                            StereoCaptureContract.Failure.ROUTED_DEVICE_NULL)
                },
                { context.getSystemService(AudioManager::class.java)?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) },
                { format(record.format) }, { format(it.clientFormat) }, { format(it.format) },
                { microphones(record) },
            ) ?: return null
            val detail = try {
                val mics = microphones(record)
                StereoCaptureContract.Detail(reason, probes, waited, record.routedDevice != null,
                    record.activeRecordingConfiguration?.audioDevice != null, mics.size,
                    mics.map { it.id }.distinct().size, mics.map { it.description }.distinct().size,
                    mics.count { it.description.isBlank() }, StereoCaptureContract.micShapes(mics), shown?.signal,
                    source, preferred, shown?.source)
            } catch (_: java.io.IOException) { null }
            catch (_: RuntimeException) { null }
            return if (authorized()) base.copy(detail = detail) else null
        }

        private fun rawSourceSupport(context: Context, authorized: () -> Boolean): StereoCaptureContract.RawSourceSupport? {
            if (!authorized()) return null
            return try {
                val manager = context.getSystemService(AudioManager::class.java) ?: return null
                val property = manager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
                if (authorized()) StereoCaptureContract.rawSupport(property) else null
            } catch (_: RuntimeException) { null }
        }

        private fun rawSourceSupported(context: Context, authorized: () -> Boolean): Boolean =
            rawSourceSupport(context, authorized) == StereoCaptureContract.RawSourceSupport.SUPPORTED

        private fun inputSet(context: Context): String? = try {
            StereoStartupMemory.deviceKey(context.getSystemService(AudioManager::class.java)
                ?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.map { it.id to it.type })
        } catch (_: RuntimeException) { null }

        /** Request only one unambiguous currently enumerated built-in input. Capability
         * arrays may be empty (Android documents arbitrary support); a known contradiction
         * denies preference. This is only request eligibility, never stereo evidence. */
        private fun preferredBuiltIn(context: Context, authorized: () -> Boolean): AudioDeviceInfo? {
            if (!authorized()) return null
            return try {
                val devices = context.getSystemService(AudioManager::class.java)
                    ?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: return null
                val external = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY,
                    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL)
                if (devices.any { it.isSource && it.type in external }) return null
                devices.filter { d ->
                    d.isSource && d.id > 0 && d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC &&
                        (d.channelCounts.isEmpty() || 2 in d.channelCounts) &&
                        (d.sampleRates.isEmpty() || StereoCaptureContract.RATE in d.sampleRates || 48_000 in d.sampleRates) &&
                        (d.encodings.isEmpty() || AudioFormat.ENCODING_PCM_16BIT in d.encodings)
                }.singleOrNull()?.takeIf { authorized() }
            } catch (_: RuntimeException) { null }
        }

        @SuppressLint("MissingPermission")
        private fun openStarted(mask: Int, authorized: () -> Boolean,
            audioSource: Int = MediaRecorder.AudioSource.MIC, preferred: AudioDeviceInfo? = null,
            onFailure: (StereoCaptureContract.Failure) -> Unit = {}): AudioRecord? {
            fun failed(reason: StereoCaptureContract.Failure): AudioRecord? {
                if (authorized()) onFailure(reason)
                return null
            }
            if (!authorized()) return null
            // Alternate sources are confined to this owner-authorized stereo attempt.
            require(mask == AudioFormat.CHANNEL_IN_STEREO ||
                (audioSource == MediaRecorder.AudioSource.MIC && preferred == null))
            val channels = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val min = try { AudioRecord.getMinBufferSize(StereoCaptureContract.RATE, mask, AudioFormat.ENCODING_PCM_16BIT) }
                catch (_: SecurityException) { return failed(StereoCaptureContract.Failure.OPEN_SECURITY) }
                catch (_: RuntimeException) { return failed(StereoCaptureContract.Failure.OPEN_MIN_BUFFER) }
            if (min <= 0) return failed(if (min == AudioRecord.ERROR_BAD_VALUE)
                StereoCaptureContract.Failure.OPEN_MIN_BUFFER_BAD_VALUE else StereoCaptureContract.Failure.OPEN_MIN_BUFFER)
            var securityDenied = false
            val recorder = DictationRecordBuffer.open(min, channels) build@ { bytes ->
                if (!authorized() || securityDenied) return@build null
                var candidate: AudioRecord? = null
                var initialized = false
                try {
                    candidate = AudioRecord.Builder()
                        .setAudioSource(audioSource)
                        .setAudioFormat(AudioFormat.Builder()
                            .setSampleRate(StereoCaptureContract.RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(mask).build())
                        .setBufferSizeInBytes(bytes).build()
                    initialized = candidate.state == AudioRecord.STATE_INITIALIZED
                    candidate.takeIf { initialized }
                } catch (_: SecurityException) { securityDenied = true; null }
                catch (_: RuntimeException) { null }
                finally { if (!initialized) candidate?.let(::release) }
            } ?: return failed(if (securityDenied) StereoCaptureContract.Failure.OPEN_SECURITY
                else StereoCaptureContract.Failure.OPEN_BUILD)
            var handedOff = false
            try {
                if (!authorized()) return null
                if (recorder.state != AudioRecord.STATE_INITIALIZED) return failed(StereoCaptureContract.Failure.OPEN_BUILD)
                if (preferred != null) {
                    // setPreferredDevice is a request, never route verification. Actual
                    // device ID must be corroborated after start before admission.
                    val accepted = if (!preferred.isSource) false else try { recorder.setPreferredDevice(preferred) }
                        catch (denied: SecurityException) { throw denied }
                        catch (_: RuntimeException) { false }
                    if (!accepted) return failed(StereoCaptureContract.Failure.PREFERRED_DEVICE_REJECTED)
                }
                if (!authorized()) return null
                recorder.startRecording()
                if (!authorized()) return null
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return failed(StereoCaptureContract.Failure.OPEN_START)
                handedOff = true
                return recorder
            } catch (_: SecurityException) { return failed(StereoCaptureContract.Failure.OPEN_SECURITY) }
            catch (_: RuntimeException) { return failed(StereoCaptureContract.Failure.OPEN_START) }
            finally { if (!handedOff) release(recorder) }
        }

        /** Caller holds existing permission and microphone foreground service. */
        @SuppressLint("MissingPermission")
        fun open(context: Context, currentForegroundSession: () -> Boolean,
            onDiagnostic: (StereoCaptureContract.StartupDiagnostic?) -> Unit = {},
            onMode: (DictationStereoTrial.Mode) -> Unit = {}): AndroidDictationPcmSource? {
            val authorized = {
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    currentForegroundSession()
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !authorized()) return null
            val memory = StereoStartupMemory.process
            memory.observeDevices(inputSet(context))
            // Read once: a rejection during this start shortens the wait from the next start on.
            val startupProbes = memory.startupProbes()
            var failure = StereoCaptureContract.Failure.OPEN_BUILD
            var diagnostic: StereoCaptureContract.StartupDiagnostic? = null
            fun mode(value: DictationStereoTrial.Mode) {
                if (authorized()) try { onMode(value) } catch (_: RuntimeException) {}
            }
            fun attempt(audioSource: Int, preferred: AudioDeviceInfo?, trying: DictationStereoTrial.Mode):
                Pair<AudioRecord, StereoCaptureContract.DirectRoute?>? {
                if (!authorized()) return null
                mode(trying)
                failure = StereoCaptureContract.Failure.OPEN_BUILD
                // Every rejected recorder is stopped/released by the same strict helper
                // before this function returns. The null fallback never opens another mic.
                return StereoCaptureContract.open(
                    { openStarted(AudioFormat.CHANNEL_IN_STEREO, authorized, audioSource, preferred) { failure = it } },
                    { candidate ->
                        failure = StereoCaptureContract.Failure.METADATA_RUNTIME
                        val scratch = ShortArray(StereoCaptureContract.FRAME * 2)
                        val meter = StereoCaptureContract.SignalMeter()
                        val startedAt = System.nanoTime()
                        var probes = 0
                        fun rejected(): StereoCaptureContract.DirectRoute? {
                            if (failure == StereoCaptureContract.Failure.MAPPING) memory.mappingRejected()
                            if (failure != StereoCaptureContract.Failure.REVOKED &&
                                failure != StereoCaptureContract.Failure.SILENCED)
                                diagnostic = describeRejected(context, candidate, authorized, failure, probes, startedAt, meter,
                                    audioSource, preferred != null) ?: diagnostic
                            return null
                        }
                        // Some devices attach the input route only once the stream is pulled, so read while waiting.
                        when (val probe = StereoCaptureContract.awaitStartup(authorized,
                            { probes++; probeDirectRoute(candidate) },
                            { drain(candidate, scratch, meter); Thread.sleep(20) },
                            startupProbes)) {
                            is StereoCaptureContract.Probe.Ready -> {
                                if (preferred != null && probe.route.device != preferred.id) {
                                    failure = StereoCaptureContract.Failure.PREFERRED_ROUTE_MISMATCH
                                    rejected()
                                } else probe.route
                            }
                            is StereoCaptureContract.Probe.Rejected -> {
                                failure = probe.reason
                                rejected()
                            }
                        }
                    }, ::release, { null }, authorized)
            }
            var selection = attempt(MediaRecorder.AudioSource.MIC, null, DictationStereoTrial.Mode.TRYING)
            var rawSupported = false
            if (selection == null && authorized() && StereoCaptureContract.mayTryAlternate(failure)) {
                val rawSupport = rawSourceSupport(context, authorized)
                rawSupported = rawSupport == StereoCaptureContract.RawSourceSupport.SUPPORTED
                if (rawSupported) selection = attempt(MediaRecorder.AudioSource.UNPROCESSED, null,
                    DictationStereoTrial.Mode.TRYING_UNPROCESSED)
                else if (StereoCaptureContract.mayTryVoiceRecognition(rawSupport, failure))
                    selection = attempt(MediaRecorder.AudioSource.VOICE_RECOGNITION, null,
                        DictationStereoTrial.Mode.TRYING_VOICE_RECOGNITION)
            }
            if (selection == null && authorized() && StereoCaptureContract.mayPreferBuiltIn(failure)) {
                val preferred = preferredBuiltIn(context, authorized)
                if (preferred != null) {
                    selection = attempt(MediaRecorder.AudioSource.MIC, preferred, DictationStereoTrial.Mode.TRYING_PREFERRED_MIC)
                    if (selection == null && rawSupported && authorized() && StereoCaptureContract.mayTryAlternate(failure) &&
                        rawSourceSupported(context, authorized)) {
                        // Re-enumerate immediately before a fresh preferred request. A
                        // hot-unplug or newly ambiguous catalog must not reuse a stale input.
                        val current = preferredBuiltIn(context, authorized)
                        if (current?.id == preferred.id) selection = attempt(MediaRecorder.AudioSource.UNPROCESSED,
                            current, DictationStereoTrial.Mode.TRYING_PREFERRED_UNPROCESSED)
                    }
                }
            }
            if (selection == null) {
                if (!authorized()) return null
                if (failure == StereoCaptureContract.Failure.OPEN_SECURITY) {
                    mode(DictationStereoTrial.Mode.INPUT_SECURITY_DENIED)
                    return null
                }
                var monoSecurityDenied = false
                val mono = openStarted(AudioFormat.CHANNEL_IN_MONO, authorized) { reason ->
                    monoSecurityDenied = reason == StereoCaptureContract.Failure.OPEN_SECURITY
                } ?: run {
                    mode(if (monoSecurityDenied) DictationStereoTrial.Mode.INPUT_SECURITY_DENIED
                        else DictationStereoTrial.Mode.MONO_OPEN_FAILED)
                    return null
                }
                selection = mono to null
            }
            val (recorder, route) = selection
            val fallback = DictationStereoTrial.fallbackFor(failure)
            if (!authorized()) { release(recorder); return null }
            try { onDiagnostic(diagnostic.takeIf { route == null }) } catch (_: RuntimeException) {}
            return AndroidDictationPcmSource(recorder, authorized, route, onMode).also {
                it.report(if (route != null) DictationStereoTrial.Mode.TRYING else fallback)
            }
        }
    }
}
