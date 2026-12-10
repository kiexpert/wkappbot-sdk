package kr.kivilab.appbot.runner;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class RunnerActivity extends Activity {
    private static final String TOYBOX = "/system/bin/toybox";
    private static final String SHELL = "/system/bin/sh";
    private static final int MAX_SCRIPT_BYTES = 4096;
    private static final int MAX_OUTPUT_BYTES = 8192;
    private Button run;
    private Button smoke;
    private Button guardProbe;
    private TextView output;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // Never execute Intent data, extras, clipboard contents, or incoming files.
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);
        scroll.addView(layout);
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText("sh / Toybox · 기기에서 실행");
        title.setTextSize(22);
        layout.addView(title);

        EditText script = new EditText(this);
        script.setId(R.id.runner_script);
        script.setHint("신뢰하는 sh 명령만 입력");
        script.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        script.setMinLines(3);
        layout.addView(script);
        run = button(layout, R.id.runner_run, "내가 입력한 명령 실행");
        smoke = button(layout, R.id.runner_smoke, "환경 확인");
        guardProbe = button(layout, R.id.runner_guard_probe, "하네스 차단 확인");
        output = new TextView(this);
        output.setId(R.id.runner_output);
        output.setText("준비 전 · 첫 실행 때 작업 폴더를 만듭니다.");
        output.setTextIsSelectable(true);
        layout.addView(output);

        run.setOnClickListener(v -> launch(script.getText().toString(), false));
        smoke.setOnClickListener(v -> launch(
                "/system/bin/toybox pwd && printf '%s\\n' WK_LOCAL_RUNNER_READY", false));
        guardProbe.setOnClickListener(v -> launch("git commit --no-verify -m diagnostic", true));
    }

    private Button button(LinearLayout layout, int id, String title) {
        Button button = new Button(this);
        button.setId(id);
        button.setText(title);
        layout.addView(button);
        return button;
    }

    private void launch(String source, boolean probeOnly) {
        if (source.trim().isEmpty() || source.indexOf(0) >= 0
                || source.getBytes(StandardCharsets.UTF_8).length > MAX_SCRIPT_BYTES) {
            output.setText("명령을 1~4096바이트로 입력하세요.");
            return;
        }
        run.setEnabled(false);
        smoke.setEnabled(false);
        guardProbe.setEnabled(false);
        output.setText("하네스 확인 중…");
        new Thread(() -> {
            String value;
            try {
                value = runLocal(source, probeOnly);
            } catch (Exception error) {
                value = "실행 실패: " + error.getClass().getSimpleName() + ": " + error.getMessage();
            }
            String result = value;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                output.setText(result);
                run.setEnabled(true);
                smoke.setEnabled(true);
                guardProbe.setEnabled(true);
            });
        }, "local-runner").start();
    }

    private String runLocal(String source, boolean probeOnly) throws Exception {
        if (!new File(TOYBOX).canExecute() || !new File(SHELL).canExecute()) {
            throw new IOException("이 기기에 시스템 sh/Toybox가 없습니다.");
        }
        File dir = new File(getFilesDir(), "work");
        boolean first = !dir.isDirectory();
        if (first && !dir.mkdir() && !dir.isDirectory()) {
            throw new IOException("작업 폴더를 만들지 못했습니다.");
        }
        String denial = preflight(source, dir);
        if (denial != null) return "하네스 차단 · 명령 미실행\n" + denial;
        // A refusal probe must never execute its canary, even if a broken hook allows it.
        if (probeOnly) return "하네스 검사 실패 · 차단 예상 명령 미실행";
        ProcessBuilder pb = new ProcessBuilder(TOYBOX, "timeout", "-k", "2", "10",
                SHELL, "-c", source).directory(dir).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", "/system/bin");
        env.put("HOME", dir.getAbsolutePath());
        env.put("TMPDIR", dir.getAbsolutePath());
        Process process = pb.start();
        FutureTask<String> collect = new FutureTask<>(() -> capture(process.getInputStream()));
        Thread reader = new Thread(collect, "local-runner-output");
        reader.setDaemon(true);
        reader.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                return "실행 제한 시간 초과.";
            }
            String result = collect.get(2, TimeUnit.SECONDS);
            int exit = process.exitValue();
            return (first ? "첫 실행 준비 완료" : "준비된 작업 폴더 재사용")
                    + " · 하네스 허용 · 종료 코드 " + exit + "\n" + result;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            reader.interrupt();
        }
    }

    /** Evaluate this exact command before launching it; absence of a usable hook is not permission. */
    private String preflight(String command, File cwd) throws Exception {
        File root = Files.createTempDirectory(getCacheDir().toPath(), "guard-").toFile();
        File tools = new File(root, "tools");
        File script = new File(tools, "wkharness-lite.sh");
        try {
            if (!tools.mkdir()) throw new IOException("하네스 작업 폴더 준비 실패");
            // Interpreted data from the signed APK. No executable download or chmod.
            try (InputStream asset = getAssets().open("wkharness-lite.sh")) {
                Files.copy(asset, script.toPath());
            }
            JSONObject request = new JSONObject()
                    .put("session_id", UUID.randomUUID().toString())
                    .put("hook_event_name", "PreToolUse")
                    .put("tool_name", "Bash")
                    .put("cwd", cwd.getAbsolutePath())
                    .put("tool_input", new JSONObject().put("command", command));
            ProcessBuilder pb = new ProcessBuilder(TOYBOX, "timeout", "-k", "1", "3",
                    SHELL, script.getAbsolutePath(), "pre").directory(cwd)
                    .redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.clear();
            env.put("PATH", "/system/bin");
            env.put("HOME", cwd.getAbsolutePath());
            env.put("WKHARNESS_LITE_DIR", root.getAbsolutePath());
            Process process = pb.start();
            FutureTask<String> collect = new FutureTask<>(() -> capture(process.getInputStream()));
            Thread reader = new Thread(collect, "local-guard-output");
            reader.setDaemon(true);
            reader.start();
            try {
                try (java.io.OutputStream input = process.getOutputStream()) {
                    input.write(request.toString().replace("\\/", "/").getBytes(StandardCharsets.UTF_8));
                }
                if (!process.waitFor(5, TimeUnit.SECONDS)) return "하네스 응답 시간 초과";
                String output = collect.get(1, TimeUnit.SECONDS).trim();
                int exit = process.exitValue();
                if (exit == 2) return output.isEmpty() ? "하네스에서 거절했어요." : output;
                if (exit != 0 || !output.isEmpty()) return "하네스 판정 오류 (종료 코드 " + exit + ")";
                return null;
            } finally {
                if (process.isAlive()) process.destroyForcibly();
                reader.interrupt();
            }
        } finally {
            script.delete();
            tools.delete();
            // Hook state lives only under the one-use directory; it cannot become a persistent bypass.
            deleteTree(new File(root, ".tmp"));
            root.delete();
        }
    }

    private static void deleteTree(File path) {
        if (Files.isSymbolicLink(path.toPath())) {
            path.delete();
            return;
        }
        File[] children = path.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        path.delete();
    }

    private static String capture(InputStream stream) throws IOException {
        try (InputStream input = stream) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            boolean truncated = false;
            for (int read; (read = input.read(buffer)) >= 0;) {
                int take = Math.min(read, MAX_OUTPUT_BYTES - data.size());
                if (take > 0) data.write(buffer, 0, take);
                if (take < read) truncated = true;
            }
            return new String(data.toByteArray(), StandardCharsets.UTF_8)
                    + (truncated ? "\n[출력 일부 생략]" : "");
        }
    }
}
