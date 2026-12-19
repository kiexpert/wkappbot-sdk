package test.appbot.existingcard;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Isolated fixture: standard visible user grants only; no playback/audio recording or auto-start. */
public final class ProofActivity extends Activity {
    private TextView result;
    private boolean resumed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        result = new TextView(this);
        result.setText("Disposable proof. No microphone samples are opened. Every action is separate.");
        content.addView(result);
        button(content, "Request notification permission", () -> {
            if (isVisibleOwnerTap()) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 11);
        });
        button(content, "Request microphone permission for type proof", () -> {
            if (isVisibleOwnerTap()) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 12);
        });
        button(content, "Post one unchanged baseline fixture card", () -> result.setText(ProofService.createBaseline(this)));
        button(content, "Tap to add microphone type (no capture)", () -> result.setText(ProofService.ownerAdd(this, false)));
        button(content, "Add type with pending baseline refresh", () -> result.setText(ProofService.ownerAdd(this, true)));
        button(content, "Schedule hidden negative probe", () -> {
            if (!isVisibleOwnerTap()) return;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (isVisibleOwnerTap()) {
                    Log.i("ExistingCardProbe", "HIDDEN_PROBE_INVALID_STILL_VISIBLE");
                    return;
                }
                String response = ProofService.ownerAdd(this, false);
                if (response.startsWith("Blocked: no visible")) ProofService.logSnapshot("HIDDEN_START_BLOCKED");
                else Log.i("ExistingCardProbe", "HIDDEN_PROBE_UNEXPECTED_RESULT");
            }, 3_800);
        });
        button(content, "Stop microphone type only", () -> result.setText(ProofService.ownerRemove(this)));
        button(content, "Exercise existing-card refresh", () -> result.setText(ProofService.normalRefresh()));
        button(content, "Read observed phase", () -> result.setText(ProofService.status()));
        button(content, "End disposable fixture", () -> result.setText(ProofService.endFixture()));
        setContentView(content);
    }

    @Override protected void onResume() { super.onResume(); resumed = true; }
    @Override protected void onPause() {
        resumed = false;
        super.onPause();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (!resumed && !hasWindowFocus()) ProofService.logSnapshot("APP_BACKGROUND");
        }, 400);
    }

    boolean isVisibleOwnerTap() {
        return resumed && !isFinishing() && !isDestroyed() && hasWindowFocus()
            && getWindow().getDecorView().isShown();
    }
    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        boolean granted = results.length == 1 && results[0] == PackageManager.PERMISSION_GRANTED;
        result.setText(granted ? "Granted; tap the intended next action yourself." : "Not granted. Nothing started.");
    }

    private void button(LinearLayout parent, String label, Runnable action) {
        var button = new Button(this);
        button.setText(label);
        button.setOnClickListener(ignored -> action.run());
        parent.addView(button);
    }
}
