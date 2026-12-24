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
        val frames = reader?.read(buffer, expected, { (probeDirectRoute(chosen) as? StereoCaptureContract.Probe.Ready)?.route }, authorized) { pcm, count ->
            chosen.read(pcm, 0, count, AudioRecord.READ_NON_BLOCKING)
        }
        if (frames != null) return frames
        buffer.fill(0)
        if (!authorized()) return AudioRecord.ERROR_INVALID_OPERATION
        // End this route before reopening; LocalPcmCapture returns WAIT, allowing
        // the producer to invalidate the old FIFO/preview before the next tick.
        needsRestart = true
        direct = null
        report(DictationStereoTrial.Mode.TRYING)
        return 0
    }

    override fun frameAccepted() {
        if (direct != null && authorized() && !needsRestart && !closed)
            report(DictationStereoTrial.Mode.VERIFIED_STEREO)
    }

    override fun restartAfterDiscontinuity(): Boolean {
        if (!needsRestart || closed || !authorized()) return false
        val old = recorder
        recorder = null
        old?.let(::release)
        if (!authorized()) return false
        recorder = openStarted(AudioFormat.CHANNEL_IN_MONO, authorized)
        needsRestart = false
        if (recorder == null || !authorized()) return false
        report(DictationStereoTrial.Mode.FALLBACK_CHANGED)
        return true
    }

    override fun activeDeviceId(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !authorized() || closed || needsRestart) return null
        val active = recorder ?: return null
        val config = active.activeRecordingConfiguration ?: return null
        if (config.isClientSilenced) return null
        // Stereo's strict inner route and the outer, independent lifecycle
        // check must agree even if the primary device getter is unavailable.
        // Keep the existing mono path unchanged.
        if (direct != null)
            return (corroborateDevice(active, config) as? StereoCaptureContract.DeviceProbe.Ready)?.id
        return active.routedDevice?.id
    }

    override fun close() {
        if (closed) return
        closed = true
        direct = null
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

        private fun diagnoseRouteNull(context: Context, record: AudioRecord, authorized: () -> Boolean) =
            StereoCaptureContract.diagnoseRouteNull(
                authorized, { record.activeRecordingConfiguration },
                {
                    corroborateDevice(record, it) == StereoCaptureContract.DeviceProbe.Rejected(
                        StereoCaptureContract.Failure.ROUTED_DEVICE_NULL)
                },
                { context.getSystemService(AudioManager::class.java)?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) },
                { format(record.format) }, { format(it.clientFormat) }, { format(it.format) },
                { microphones(record) },
            )

        @SuppressLint("MissingPermission")
        private fun openStarted(mask: Int, authorized: () -> Boolean): AudioRecord? {
            if (!authorized()) return null
            val channels = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val min = AudioRecord.getMinBufferSize(StereoCaptureContract.RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return null
            val recorder = DictationRecordBuffer.open(min, channels) { bytes ->
                try {
                    val candidate = AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(AudioFormat.Builder()
                            .setSampleRate(StereoCaptureContract.RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(mask).build())
                        .setBufferSizeInBytes(bytes).build()
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) candidate
                    else null.also { candidate.release() }
                } catch (_: RuntimeException) { null }
            } ?: return null
            var handedOff = false
            try {
                if (recorder.state != AudioRecord.STATE_INITIALIZED || !authorized()) return null
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING || !authorized()) return null
                handedOff = true
                return recorder
            } catch (_: RuntimeException) { return null }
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
            var fallback = DictationStereoTrial.Mode.FALLBACK_MONO
            var diagnostic: StereoCaptureContract.StartupDiagnostic? = null
            val selection = StereoCaptureContract.open(
                { openStarted(AudioFormat.CHANNEL_IN_STEREO, authorized) },
                { candidate ->
                    // Only during initial startup; reuse the same recorder and give the
                    // Android recording configuration at most 4 x 20ms to appear.
                    when (val probe = StereoCaptureContract.awaitStartup(authorized,
                        { probeDirectRoute(candidate) }, { Thread.sleep(20) })) {
                        is StereoCaptureContract.Probe.Ready -> probe.route
                        is StereoCaptureContract.Probe.Rejected -> {
                            fallback = DictationStereoTrial.fallbackFor(probe.reason)
                            if (probe.reason == StereoCaptureContract.Failure.ROUTED_DEVICE_NULL)
                                diagnostic = diagnoseRouteNull(context, candidate, authorized)
                            null
                        }
                    }
                }, ::release, { openStarted(AudioFormat.CHANNEL_IN_MONO, authorized) },
                authorized) ?: return null
            val (recorder, route) = selection
            if (!authorized()) { release(recorder); return null }
            try { onDiagnostic(diagnostic) } catch (_: RuntimeException) {}
            return AndroidDictationPcmSource(recorder, authorized, route, onMode).also {
                it.report(if (route != null) DictationStereoTrial.Mode.TRYING else fallback)
            }
        }
    }
}
