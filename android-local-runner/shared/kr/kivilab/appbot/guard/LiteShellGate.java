package kr.kivilab.appbot.guard;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Local preflight from a signed APK asset. Not a substitute for OS isolation. */
public final class LiteShellGate {
    private static final String TOYBOX = "/system/bin/toybox";
    private static final String SHELL = "/system/bin/sh";

    @FunctionalInterface
    public interface Asset { InputStream open() throws IOException; }
    private LiteShellGate() {}

    /** The reader the hook sources from beside itself; alone the hook judges only the first 2000 bytes. */
    public static final String COMPANION = "wkharness-lite-gate.sh";

    /**
     * For a command the caller has already put through the risk floor itself (too long for the shell reader): only
     * that one function is replaced, and every other check of the hook still runs on the command.
     */
    private static final String RISK_JUDGED = "\nrisk() { RISK=\"\"; return 0; }\n";

    /** Evaluate this exact command before launching it; absence of a usable hook is not permission. */
    public static String evaluate(File cache, Asset assetSource, Asset companionSource, String command, File cwd) throws Exception {
        return evaluate(cache, assetSource, companionSource, command, cwd, false);
    }

    public static String evaluate(File cache, Asset assetSource, Asset companionSource, String command, File cwd,
                                  boolean riskJudged) throws Exception {
        File root = Files.createTempDirectory(cache.toPath(), "guard-").toFile();
        File tools = new File(root, "tools");
        File script = new File(tools, "wkharness-lite.sh");
        File companion = new File(tools, COMPANION);
        try {
            if (!tools.mkdir()) throw new IOException("하네스 작업 폴더 준비 실패");
            // Interpreted data from the signed APK. No executable download or chmod.
            try (InputStream asset = assetSource.open()) {
                Files.copy(asset, script.toPath());
            }
            // Never judge without the whole-command reader.
            try (InputStream asset = companionSource.open()) {
                Files.copy(asset, companion.toPath());
            } catch (IOException missing) {
                return "하네스 동반 파일이 없어 실행하지 않았어요 (" + COMPANION + ")";
            }
            if (companion.length() == 0) return "하네스 동반 파일이 비어 있어 실행하지 않았어요 (" + COMPANION + ")";
            if (riskJudged) {
                Files.write(companion.toPath(), RISK_JUDGED.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
            }
            JSONObject request = new JSONObject()
                    .put("session_id", UUID.randomUUID().toString())
                    .put("hook_event_name", "PreToolUse")
                    .put("tool_name", "Bash")
                    .put("cwd", cwd.getAbsolutePath())
                    .put("tool_input", new JSONObject().put("command", command));
            ProcessBuilder pb = new ProcessBuilder(TOYBOX, "timeout", "-k", "1", "8",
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
                if (!process.waitFor(10, TimeUnit.SECONDS)) return "하네스 응답 시간 초과";
                String output = collect.get(1, TimeUnit.SECONDS).trim();
                int exit = process.exitValue();
                return verdictFor(exit, output);
            } finally {
                if (process.isAlive()) process.destroyForcibly();
                reader.interrupt();
            }
        } finally {
            script.delete();
            companion.delete();
            tools.delete();
            // Hook state lives only under the one-use directory; it cannot become a persistent bypass.
            deleteTree(new File(root, ".tmp"));
            root.delete();
        }
    }

    /** Exit code + output of the judge -> refusal text (null = allowed). 124/137 is the timeout kill: a named, retryable refusal, never a bare code. */
    public static String verdictFor(int exit, String output) {
        if (exit == 2) return output.isEmpty() ? "하네스에서 거절했어요." : output;
        if (exit == 124 || exit == 137) return "하네스 판정이 시간 초과됐어요 (phone busy, harness_timeout). 명령은 실행되지 않았어요. 잠시 후 같은 요청(같은 requestId)을 다시 보내세요.";
        if (exit != 0 || !output.isEmpty()) return "하네스 판정 오류 (종료 코드 " + exit + ")";
        return null;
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
            for (int read; (read = input.read(buffer)) >= 0;) {
                int take = Math.min(read, 8192 - data.size());
                if (take > 0) data.write(buffer, 0, take);
            }
            return new String(data.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
