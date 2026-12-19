package test.appbot.micfixture;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.IBinder;
import java.util.ArrayDeque;
import java.util.List;

/** Observes only this recorder's configured state. Never consumes audio samples. */
public final class RecordStatusService extends Service {
    private static final ArrayDeque<String> transitions = new ArrayDeque<>();
    private static int recorderStarts;
    private AudioRecord record;
    private final AudioManager.AudioRecordingCallback callback = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> ignored) {
            checkOwnConfiguration();
        }
    };

    private static synchronized void event(String value) {
        if (value.equals(transitions.peekLast())) return;
        if (transitions.size() == 28) transitions.removeFirst();
        transitions.addLast(value);
    }

    public static synchronized String snapshot() {
        return "recorderStarts=" + recorderStarts + " states=" + String.join(",", transitions);
    }

    private void checkOwnConfiguration() {
        if (record == null) return;
        AudioRecordingConfiguration own = record.getActiveRecordingConfiguration();
        if (own != null) event(own.isClientSilenced() ? "OS_SILENCED" : "OS_ACTIVE");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!MainActivity.disposableEmulator() ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (record != null) return START_NOT_STICKY;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(
                "mic-fixture", "Microphone arbitration fixture", NotificationManager.IMPORTANCE_LOW));
            Notification note = new Notification.Builder(this, "mic-fixture")
                .setContentTitle("Synthetic microphone arbitration probe")
                .setContentText("No speech is read or saved.")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build();
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(16000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
                                                 AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException();
            // Same ordinary source in both peers. Do not set roles or override privacy-sensitive policy.
            record = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format).setBufferSizeInBytes(min).build();
            record.registerAudioRecordingCallback(getMainExecutor(), callback);
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IllegalStateException();
            synchronized (RecordStatusService.class) { recorderStarts++; }
            event("REQUEST_STARTED");
            checkOwnConfiguration();
        } catch (RuntimeException failure) {
            event("START_ERROR");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        AudioRecord prior = record;
        record = null;
        if (prior != null) {
            prior.unregisterAudioRecordingCallback(callback);
            try {
                if (prior.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) prior.stop();
            } finally {
                prior.release();
            }
        }
        event("REQUEST_STOPPED");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
