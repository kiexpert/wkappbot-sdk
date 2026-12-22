package kr.kivilab.appbot.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build

/** Only for an authorized microphone foreground service. No ownership of permissions or UI. */
internal class AndroidDictationPcmSource private constructor(
    private var recorder: AudioRecord?,
    private val authorized: () -> Boolean,
    private val stereoObserver: StereoPcmObserver?,
    private var stereoRoute: StereoCaptureContract.DirectRoute?,
) : LocalPcmCapture.Source {
    private val stereoReader = stereoObserver?.let { StereoCaptureContract.Reader(it) }
    private var closed = false
    private var routeDiscontinuity = false
    private var restartNanos: Long? = null
    override val capacitySamples: Int get() = recorder?.bufferSizeInFrames ?: 0

    override fun read(buffer: ShortArray): Int {
        val active = recorder ?: return AudioRecord.ERROR_INVALID_OPERATION
        if (!authorized()) return AudioRecord.ERROR_INVALID_OPERATION
        val expected = stereoRoute ?: return active.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
        val frames = stereoReader?.read(buffer, expected, { directRoute(active) }, authorized) { pcm, count ->
            active.read(pcm, 0, count, AudioRecord.READ_NON_BLOCKING)
        }
        if (frames != null) return frames
        // Mapping/format/route changed or read failed. Never pass transition PCM or direction.
        buffer.fill(0)
        stereoRoute = null
        clearDirection()
        // The old queue is discarded at release, before the replacement starts.
        restartNanos = System.nanoTime()
        recorder = null
        release(active)
        // LocalPcmCapture checks route identity after the read; force a discontinuity even
        // if Android reopens the same routed device ID in mono.
        routeDiscontinuity = true
        recorder = if (authorized()) openStarted(AudioFormat.CHANNEL_IN_MONO, authorized) else null
        return if (recorder != null) 0 else AudioRecord.ERROR_INVALID_OPERATION
    }

    override fun takeRestartNanos(): Long? = restartNanos.also { restartNanos = null }

    override fun activeDeviceId(): Int? {
        if (!authorized() || closed) return null
        if (routeDiscontinuity) {
            routeDiscontinuity = false
            return null
        }
        val active = recorder ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val config = active.activeRecordingConfiguration ?: return null
        if (config.isClientSilenced) return null
        return active.routedDevice?.id
    }

    private fun clearDirection() {
        try { stereoObserver?.onDiscontinuity() } catch (_: RuntimeException) {}
    }

    override fun close() {
        if (closed) return
        closed = true
        stereoRoute = null
        clearDirection()
        val active = recorder
        recorder = null
        active?.let(::release)
    }

    companion object {
        private fun release(recorder: AudioRecord) {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } catch (_: IllegalStateException) {
                // A disconnected route may already be stopped.
            } finally {
                recorder.release()
            }
        }

        /** Only locally held metadata, never logged or persisted. HAL mappings may change during recording:
         * https://developer.android.com/reference/android/media/AudioRecord#getActiveMicrophones()
         * https://developer.android.com/reference/android/media/MicrophoneInfo#getChannelMapping()
         * Recheck on both boundaries of opted-in stereo blocks; mono retains its existing route checks.
         */
        private fun directRoute(record: AudioRecord): StereoCaptureContract.DirectRoute? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            return try {
                val configuration = record.activeRecordingConfiguration ?: return null
                val format = record.format
                val device = record.routedDevice?.id
                val mics = record.activeMicrophones.map { mic ->
                    StereoCaptureContract.Mic(mic.id, mic.description, mic.channelMapping.map {
                        StereoCaptureContract.Channel(it.first, it.second == MicrophoneInfo.CHANNEL_MAPPING_DIRECT)
                    })
                }
                // Configured stereo alone is insufficient: require client format and DIRECT per-channel proof.
                val client = configuration.clientFormat
                val deviceFormat = configuration.format
                if (listOf(client, deviceFormat).any { it.channelCount != 2 ||
                        it.sampleRate != StereoCaptureContract.RATE ||
                        it.encoding != AudioFormat.ENCODING_PCM_16BIT }) return null
                StereoCaptureContract.verify(format.sampleRate, format.encoding == AudioFormat.ENCODING_PCM_16BIT,
                    format.channelCount, device, configuration.isClientSilenced, mics)
            } catch (_: java.io.IOException) { null }
            catch (_: RuntimeException) { null }
        }

        /** Caller already holds permission and foreground consent. No consumer => exact existing mono selection. */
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
                            .setChannelMask(mask)
                            .build())
                        .setBufferSizeInBytes(bytes)
                        .build()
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

        @SuppressLint("MissingPermission")
        fun open(context: Context, currentForegroundSession: () -> Boolean,
                 stereoObserver: StereoPcmObserver? = null): AndroidDictationPcmSource? {
            val authorized = {
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    currentForegroundSession()
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !authorized()) return null
            val (recorder, route) = StereoCaptureContract.preferStereo(stereoObserver,
                { openStarted(AudioFormat.CHANNEL_IN_STEREO, authorized) },
                { directRoute(it).takeIf { authorized() } }, ::release,
                { openStarted(AudioFormat.CHANNEL_IN_MONO, authorized) }) ?: return null
            if (!authorized()) {
                release(recorder)
                return null
            }
            return AndroidDictationPcmSource(recorder, authorized, stereoObserver, route)
        }
    }
}
