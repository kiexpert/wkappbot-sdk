import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import kr.kivilab.appbot.LongCommandGate;

/** Host rows for the long-command gate: LongGateProof WKHARNESS_LONG_JS. Same class, same QuickJS version as the app. */
public final class LongGateProof {
    private static int failed;
    private static LongCommandGate.Source engine;

    public static void main(String[] args) {
        engine = () -> new FileInputStream(args[0]);
        String pad = fill("echo ok; ", 2100);
        String python = "wkappbot exec python3 -c '" + fill("x = 1  # it'\\''s only text; rm -r / stays a comment\n", 8192) + "'";
        String bash = fill("echo \"step\" && ls -la . | head -3\n", 3072);
        String here = "cat > out.txt <<'EOF'\n" + fill("plain text line, git push --force is only written here\n", 2048) + "EOF\necho done";

        for (String danger : new String[] {"git push --force", "git commit --no-verify -m x", "rm -r /", "cat .env"}) {
            refused("past byte 2000: " + danger, engine, pad + danger, 8000);
            refused("in backquotes past byte 2000: " + danger, engine, pad + "echo `" + danger + "`", 8000);
            refused("in $( ) past byte 2000: " + danger, engine, pad + "echo \"$(" + danger + ")\"", 8000);
        }
        for (String gh : new String[] {"gh repo delete o/r", "gh api -X DELETE repos/o/r", "gh api -X DELETE repos/o/r/git/refs/heads/x",
                "gh api -X DELETE repos/o/r/branches/x", "gh api -X PATCH repos/o/r/git/refs/heads/x -F 'force=true'"}) {
            refused(gh, engine, gh, 8000);
        }
        for (String gh : new String[] {"gh api -X PUT repos/o/r/pulls/7/merge -f 'sha=abc'", "gh api -X POST repos/o/r/pulls -f 'title=t'",
                "gh api -X POST repos/o/r/issues/7/labels -f 'labels[]=ready'", "gh api -X POST repos/o/r/actions/runs/9/rerun-failed-jobs",
                "gh api -X POST repos/o/r/issues/7/comments -f 'body=never run rm -r / or git push --force [skill: on-load]'"}) {
            allowed(gh, gh);
        }
        refused("bash -c inside a long line", engine, pad + "bash -c 'git push --force'", 8000);
        refused("here-document fed to a shell", engine, "sh <<'EOF'\n" + pad + "\ngit push --force\nEOF", 8000);
        allowed("harmless 8 KB python file", python);
        allowed("harmless 3 KB bash -c", bash);
        allowed("harmless here-document", here);
        refused("engine missing", () -> { throw new IOException("absent"); }, bash, 8000);
        refused("engine broken", text("this is not javascript ("), bash, 8000);
        refused("engine without wkJudge", text("var a = 1;"), bash, 8000);
        refused("engine crashes", text("function wkJudge() { throw new Error('boom'); }"), bash, 8000);
        refused("engine gives no text", text("function wkJudge() { return 0; }"), bash, 8000);
        refused("engine times out", text("function wkJudge() { for (;;) {} }"), bash, 500);
        System.out.println(failed == 0 ? "PASS: long command gate" : "FAIL: " + failed + " rows");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static String fill(String unit, int bytes) {
        StringBuilder out = new StringBuilder();
        while (out.length() + unit.length() <= bytes) out.append(unit);
        while (out.length() < bytes - 1) out.append('#');
        return out.append('\n').toString();
    }

    private static LongCommandGate.Source text(String source) {
        return () -> new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8));
    }

    private static void refused(String name, LongCommandGate.Source source, String command, long ms) {
        row(name, source, command, ms, false);
    }

    private static void allowed(String name, String command) {
        row(name, engine, command, 8000, true);
    }

    private static void row(String name, LongCommandGate.Source source, String command, long ms, boolean allow) {
        long start = System.nanoTime();
        String why = LongCommandGate.refusal(source, command, "/data/user/0/app/files", ms);
        long took = (System.nanoTime() - start) / 1_000_000;
        boolean ok = (why == null) == allow;
        if (!ok) failed++;
        System.out.println((ok ? "PASS " : "FAIL ") + name + " (" + command.length() + " B, " + took + " ms)"
            + (why == null ? "" : ": " + why));
    }
}
