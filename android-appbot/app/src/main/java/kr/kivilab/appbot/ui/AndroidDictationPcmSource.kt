package kr.kivilab.appbot.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build

/** Only for an authorized microphone foreground service. No ownership of permissions or UI. */
internal class AndroidDictationPcmSource private constructor(
    private val recorder: AudioRecord,
) : LocalPcmCapture.Source {
    override val capacitySamples: Int get() = recorder.bufferSizeInFrames

    override fun read(buffer: ShortArray): Int =
        recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)

    override fun activeDeviceId(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val config = recorder.activeRecordingConfiguration ?: return null
        if (config.isClientSilenced) return null
        return recorder.routedDevice?.id
    }

    override fun close() {
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
        } catch (_: IllegalStateException) {
            // A disconnected route may already be stopped.
        } finally {
            recorder.release()
        }
    }

    companion object {
        /** Caller must be in the microphone service after startForeground has succeeded. */
        @SuppressLint("MissingPermission") // Checked immediately and rechecked by the capture worker.
        fun open(context: Context, currentForegroundSession: () -> Boolean): AndroidDictationPcmSource? {
            fun authorized() =
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    currentForegroundSession()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !authorized()) return null
            val min = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (min <= 0) return null
            val recorder = DictationRecordBuffer.open(min) { bytes ->
                try {
                    val candidate = AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(AudioFormat.Builder()
                            .setSampleRate(16_000)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                        .setBufferSizeInBytes(bytes)
                        .build()
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) candidate
                    else null.also { candidate.release() }
                } catch (_: RuntimeException) {
                    null
                }
            } ?: return null
            val source = AndroidDictationPcmSource(recorder)
            var handedOff = false
            try {
                if (recorder.state != AudioRecord.STATE_INITIALIZED || !authorized()) return null
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING || !authorized()) return null
                handedOff = true
                return source
            } catch (_: RuntimeException) {
                return null
            } finally {
                if (!handedOff) source.close()
            }
        }
    }
}
