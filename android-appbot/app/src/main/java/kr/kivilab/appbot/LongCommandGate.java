package kr.kivilab.appbot;

import app.cash.quickjs.QuickJs;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The harness risk floor for a command too long for the shell hook. The rules are the pinned harness's own JS files,
 * packed into one asset by prepare-harness.py and run in QuickJS. Every failure refuses: no asset, a broken script,
 * an engine error, an answer that is not text, or no answer in time.
 *
 * Java, and nothing Android in it, so the host proof (long-gate-proof) runs the same class on the same engine.
 */
public final class LongCommandGate {
    public static final String ASSET = "wkharness-long.js";
    /** UTF-8 bytes; the shell companion reads no command longer than this. */
    public static final int LIMIT = 1024;

    public interface Source {
        InputStream open() throws IOException;
    }

    private LongCommandGate() {}

    /** null when the command may run, else why it may not. */
    public static String refusal(Source engine, String command, String cwd, long timeoutMs) {
        FutureTask<Object> task = new FutureTask<>(() -> judge(engine, command, cwd));
        // QuickJS cannot be interrupted: a judge that never answers is left on its daemon thread and the command refused.
        Thread thread = new Thread(null, task, "long-command-gate", 4L << 20);
        thread.setDaemon(true);
        try {
            thread.start();
            Object why = task.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (!(why instanceof String)) return "long command check gave no verdict";
            return ((String) why).isEmpty() ? null : (String) why;
        } catch (TimeoutException e) {
            return "long command check timed out";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "long command check was interrupted";
        } catch (Throwable e) {
            return "long command check unavailable";
        }
    }

    private static Object judge(Source engine, String command, String cwd) throws IOException {
        String source = read(engine);
        QuickJs js = QuickJs.create();
        try {
            js.evaluate(source, ASSET);
            return js.evaluate("wkJudge(" + quote(command) + "," + quote(cwd) + ")", "judge");
        } finally {
            js.close();
        }
    }

    private static String read(Source engine) throws IOException {
        try (InputStream in = engine.open()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) out.write(buffer, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static String quote(String text) {
        StringBuilder out = new StringBuilder(text.length() + 16).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c == 0x2028 || c == 0x2029) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
