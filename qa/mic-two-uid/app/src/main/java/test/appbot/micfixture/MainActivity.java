package test.appbot.micfixture;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView state;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            state.setText(RecordStatusService.snapshot());
            ui.postDelayed(this, 200);
        }
    };

    static boolean disposableEmulator() {
        return BuildConfig.DEBUG &&
                ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)) &&
                (Build.FINGERPRINT.startsWith("google/sdk_gphone") || Build.FINGERPRINT.startsWith("generic"));
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        state = new TextView(this);
        state.setText(disposableEmulator() ? "IDLE" : "Blocked: disposable emulator only");
        layout.addView(state);
        setContentView(layout);
        if (!disposableEmulator()) return;

        Button start = new Button(this);
        start.setText("Start synthetic arbitration probe");
        start.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
                return;
            }
            startForegroundService(new Intent(this, RecordStatusService.class));
        });
        layout.addView(start);

        Button stop = new Button(this);
        stop.setText("Stop probe and close");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, RecordStatusService.class));
            finish();
        });
        layout.addView(stop);
    }

    @Override public void onResume() {
        super.onResume();
        if (disposableEmulator()) ui.post(refresh);
    }

    @Override public void onPause() {
        ui.removeCallbacks(refresh);
        super.onPause();
    }
}
