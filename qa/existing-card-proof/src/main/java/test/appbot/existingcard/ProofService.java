package test.appbot.existingcard;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;

/** Pure foreground-type exercise. Intentionally contains no audio or microphone acquisition. */
public final class ProofService extends Service {
    private static final int ID = 8765;
    private static final String CHANNEL = "appbot_mcp";
    private static final int SPECIAL = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
    private static final int BOTH = SPECIAL | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
    private static ProofService instance;             // Main-thread only, never persisted.
    private static String pendingBaseline;
    private static String observed = "No fixture card or type.";
    private static long ticketDeadline;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Notification original;
    private byte[] approvedFields;
    private boolean typed;
    private boolean transition;
    private boolean deferredRefresh;
    private boolean terminal;
    private int phaseSerial;
    private long observations;
    private final String bridgeId = UUID.randomUUID().toString(); // disposable fixture identity only

    static String createBaseline(ProofActivity owner) {
        mainThread();
        if (!owner.isVisibleOwnerTap() || instance != null || owner.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return "Baseline blocked: visible tap and granted notification required.";
        pendingBaseline = UUID.randomUUID().toString();
        ticketDeadline = SystemClock.elapsedRealtime() + 1_500;
        try {
            owner.startForegroundService(new Intent(owner, ProofService.class).putExtra("request", pendingBaseline));
            return "Baseline requested only.";
        } catch (RuntimeException denied) {
            pendingBaseline = null;
            return "Android refused the baseline start.";
        }
    }
    static String ownerAdd(ProofActivity owner, boolean queuedNormalRefresh) {
        mainThread();
        if (!owner.isVisibleOwnerTap() || instance == null) return "Blocked: no visible owner tap or baseline.";
        return instance.addMicrophoneType(queuedNormalRefresh);
    }
    static void logSnapshot(String label) {
        mainThread();
        if (instance != null) instance.evidence(label);
    }
    static String ownerRemove(ProofActivity owner) {
        mainThread();
        if (!owner.isVisibleOwnerTap() || instance == null) return "Stop unavailable here; return visibly.";
        return instance.removeMicrophoneType();
    }
    static String normalRefresh() {
        mainThread();
        if (instance != null) instance.refresh();
        return observed;
    }
    static String status() {
        mainThread();
        return observed;
    }
    static String endFixture() {
        mainThread();
        if (instance != null) instance.fail("Fixture ended; no microphone used.");
        return observed;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        mainThread();
        String ticket = pendingBaseline;
        pendingBaseline = null;
        if (instance != null || ticket == null || intent == null ||
                !ticket.equals(intent.getStringExtra("request")) || SystemClock.elapsedRealtime() >= ticketDeadline) {
            if (instance == null) stopSelf();
            return START_NOT_STICKY;
        }
        try {
            NotificationManager nm = notifications();
            if (!nm.areNotificationsEnabled() ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                stopSelf();
                return START_NOT_STICKY;
            }
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "WKAppBot MCP", NotificationManager.IMPORTANCE_LOW));
            if (!noticeSettingsEnabled()) {
                stopSelf();
                return START_NOT_STICKY;
            }
            PendingIntent originalClick = PendingIntent.getActivity(this, 0,
                new Intent(this, ProofActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            original = new Notification.Builder(this, CHANNEL)
                .setContentIntent(originalClick)
                .setContentTitle("AppBot waiting")
                .setContentText("AIs: none connected")
                .setStyle(new Notification.BigTextStyle().bigText("AIs: none connected\ntools 0 · no tool calls yet"))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
            approvedFields = fingerprint(original);
            instance = this;
            typedTransition(SPECIAL, "BASELINE");
        } catch (RuntimeException failure) {
            fail("Baseline unavailable; no microphone used.");
        }
        return START_NOT_STICKY;
    }

    private String addMicrophoneType(boolean queuedNormalRefresh) {
        if (terminal || transition || typed || getForegroundServiceType() != SPECIAL || !stopCardMatches())
            return "Type upgrade blocked; exact ongoing card and base type required.";
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            evidence("MIC_PERMISSION_DENIED");
            return "Type upgrade blocked; microphone permission required.";
        }
        // Deliberately seed one ordinary refresh, which verification flushes only after
        // checking the exact platform type and the still-identical card.
        if (queuedNormalRefresh) deferredRefresh = true;
        typedTransition(BOTH, "TYPE_ADDED");
        return observed;
    }

    private String removeMicrophoneType() {
        if (terminal) return observed;
        typed = false; // Suspend any modeled admission before checking card/permissions.
        if (phaseSerial == 0 || !stopCardMatches()) {
            fail("Same card missing at Stop; no replacement post created.");
            return observed;
        }
        // Explicit Stop supersedes an in-progress scheduled verification. No callbacks can
        // later make a stopped token active.
        typedTransition(SPECIAL, "TYPE_REMOVED");
        return observed;
    }

    private void typedTransition(int requiredType, String marker) {
        transition = true;
        int generation = ++phaseSerial;
        try {
            if (!noticeSettingsEnabled() || !Arrays.equals(approvedFields, fingerprint(original))) {
                fail("Original card or settings invalid; no replacement post.");
                return;
            }
            // This is the sole typed call. The same Notification object, channel and ID
            // used at baseline are passed both ways. Framework may still internally post.
            startForeground(ID, original, requiredType);
            observed = "Verifying " + marker + "…";
            // Android can defer ordinary initial FGS presentation. Don't alter behavior flags.
            long deadline = SystemClock.elapsedRealtime() + ("BASELINE".equals(marker) ? 16_000L : 2_000L);
            verify(generation, requiredType, marker, deadline);
        } catch (RuntimeException denied) {
            fail("Android refused the exact transition; no capture and fixture closed.");
        }
    }

    private void verify(int generation, int type, String marker, long deadline) {
        if (terminal || generation != phaseSerial) return;
        if (!noticeSettingsEnabled() || (type == BOTH &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)) {
            fail("Permission or card visibility lost.");
            return;
        }
        if (getForegroundServiceType() == type && stopCardMatches()) {
            typed = type == BOTH;
            transition = false;
            observed = marker + " OK · one original card, no microphone used.";
            evidence(marker);
            if (deferredRefresh) {
                deferredRefresh = false;
                refresh();
            }
            watch(generation);
            return;
        }
        if (SystemClock.elapsedRealtime() >= deadline) {
            fail("Card identity or exact platform type did not verify.");
            return;
        }
        main.postDelayed(() -> verify(generation, type, marker, deadline), 25);
    }

    private void watch(int generation) {
        if (terminal || phaseSerial != generation) return;
        if (!stopCardMatches() || (typed &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)) {
            fail("Existing fixture card or microphone permission lost.");
            return;
        }
        main.postDelayed(() -> watch(generation), 200);
    }

    private void refresh() {
        if (terminal) return;
        if (transition) { deferredRefresh = true; return; }
        if (!stopCardMatches()) {
            fail("Normal refresh could not preserve existing card.");
            return;
        }
        // Explicit synthetic counterpart to the current AppBot status refresh path.
        // Always serialized with typedTransition, and never rewrites the fixture payload.
        try {
            notifications().notify(ID, original);
            if (!stopCardMatches()) {
                fail("Same-card refresh did not verify.");
                return;
            }
            observed += " Refresh verified.";
            evidence("REFRESH_VERIFIED");
        } catch (RuntimeException denied) {
            fail("Existing-card refresh failed.");
        }
    }

    private void evidence(String label) {
        if (terminal || !stopCardMatches()) {
            Log.i("ExistingCardProbe", label + " NO_MATCH");
            return;
        }
        var active = notifications().getActiveNotifications();
        if (active.length != 1 || active[0].getId() != ID || active[0].getTag() != null ||
            !Arrays.equals(approvedFields, fingerprint(active[0].getNotification())) ||
            !Objects.equals(original.contentIntent, active[0].getNotification().contentIntent)) {
            Log.i("ExistingCardProbe", label + " NO_MATCH");
            return;
        }
        try {
            // Canonical hash covers only the synthetic existing card fields. No device IDs or audio.
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(fingerprint(active[0].getNotification()));
            StringBuilder digits = new StringBuilder(64);
            for (byte v : hash) digits.append(String.format(java.util.Locale.ROOT, "%02x", v & 0xff));
            Log.i("ExistingCardProbe", label + " count=1 id=" + ID + " channel=" + CHANNEL
                + " actions=0 key=" + active[0].getKey() + " card=" + digits
                + " mask=" + Integer.toHexString(getForegroundServiceType()) + " bridge=" + bridgeId);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private NotificationManager notifications() { return getSystemService(NotificationManager.class); }
    private boolean noticeSettingsEnabled() {
        try {
            var nm = notifications();
            var ch = nm.getNotificationChannel(CHANNEL);
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                && nm.areNotificationsEnabled() && ch != null && ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
        } catch (RuntimeException denied) { return false; }
    }

    private boolean stopCardMatches() {
        try {
            if (!noticeSettingsEnabled() || original == null) return false;
            var active = notifications().getActiveNotifications();
            if (active.length != 1 || active[0].getId() != ID || active[0].getTag() != null) return false;
            Notification actual = active[0].getNotification();
            observations++;
            return Arrays.equals(approvedFields, fingerprint(actual))
                && Objects.equals(original.contentIntent, actual.contentIntent);
        } catch (RuntimeException denied) { return false; }
    }

    /** Canonical bytes for visible fixture fields. OS-only parcel metadata is not compared. */
    private static byte[] fingerprint(Notification card) {
        try {
            var bytes = new ByteArrayOutputStream();
            var data = new DataOutputStream(bytes);
            data.writeUTF(card.getChannelId());
            data.writeUTF(Objects.toString(card.extras.getCharSequence(Notification.EXTRA_TITLE), ""));
            data.writeUTF(Objects.toString(card.extras.getCharSequence(Notification.EXTRA_TEXT), ""));
            data.writeUTF(Objects.toString(card.extras.getCharSequence(Notification.EXTRA_BIG_TEXT), ""));
            data.writeInt(card.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_ONLY_ALERT_ONCE));
            data.writeInt(card.actions == null ? 0 : card.actions.length);
            data.writeInt(card.getSmallIcon().getResId());
            data.writeLong(card.when);
            return bytes.toByteArray();
        } catch (IOException impossible) { throw new AssertionError(impossible); }
    }

    private void fail(String reason) {
        if (terminal) return;
        terminal = true;
        typed = false;
        transition = false;
        phaseSerial++;
        main.removeCallbacksAndMessages(null);
        observed = reason + " Checks=" + observations;
        Log.i("ExistingCardProbe", "FIXTURE_TERMINAL " + reason);
        // In the disposable fixture this ends the whole fixture. This is not a design to
        // stop or alter a running production MCP service when a type-only rollback fails.
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        terminal = true;
        typed = false;
        main.removeCallbacksAndMessages(null);
        if (instance == this) instance = null;
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent ignored) { return null; }
    private static void mainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("main-thread coordinator");
    }
}
