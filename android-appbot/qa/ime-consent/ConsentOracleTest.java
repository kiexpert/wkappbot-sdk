import java.util.UUID;

public final class ConsentOracleTest {
    private static final ConsentOracle.Focus ONE =
        new ConsentOracle.Focus("test.wkappbot.fixture", 0, 4, "node.one", "editor.one", 1, 10, true, true, true);
    private static final long NOW = 40_000;

    public static void main(String[] args) {
        sameFieldAndOnce();
        deniedOnAnyChangedIdentity();
        rejectsUnprovenOrSensitive();
        staleAndDismissal();
        proposalIsNotApproval();
        boundedPlainText();
        System.out.println("PASS: local-consent protocol admits only a fresh, proven same field; no Android input was sent");
    }

    private static void sameFieldAndOnce() {
        var oracle = new ConsentOracle();
        var p = fresh(oracle);
        check("안녕하세요 café 🙂".equals(p.proposedPlainText()), "exact preview text");
        check(p.toString().equals("LocalPrompt[redacted]"), "never stringify preview text or IDs");
        expect(ConsentOracle.Verdict.WOULD_ADMIT, oracle.modelLocalApproval(p.id(), ONE, NOW + 1));
        expect(ConsentOracle.Verdict.NO_PENDING, oracle.modelLocalApproval(p.id(), ONE, NOW + 2));
    }

    private static void deniedOnAnyChangedIdentity() {
        rejectAfterPrompt(focus(0, 4, "node.two", "editor.two", 1, 10, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        rejectAfterPrompt(focus(0, 4, "node.two", "editor.one", 1, 10, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        rejectAfterPrompt(focus(0, 4, "node.one", "editor.two", 1, 10, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        rejectAfterPrompt(focus(0, 5, "node.one", "editor.one", 1, 10, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        rejectAfterPrompt(focus(1, 4, "node.one", "editor.one", 1, 10, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        rejectAfterPrompt(focus(0, 4, "node.one", "editor.one", 2, 10, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        // Away and back / restarted editor still has different generation; do not accept stale approval.
        rejectAfterPrompt(focus(0, 4, "node.one", "editor.one", 1, 11, true, true, true), ConsentOracle.Verdict.FOCUS_CHANGED);
        rejectAfterPrompt(new ConsentOracle.Focus("other.fixture", 0, 4, "node.one", "editor.one", 1, 10, true, true, true),
            ConsentOracle.Verdict.FOCUS_CHANGED);
    }

    private static void rejectsUnprovenOrSensitive() {
        for (var f : new ConsentOracle.Focus[] {
            null,
            focus(0, 4, null, "editor.one", 1, 10, true, true, true),
            focus(0, 4, "node.one", null, 1, 10, true, true, true),
            focus(0, 4, "node.one", "editor.one", 1, 10, true, true, false),
            focus(0, 4, "node.one", "editor.one", 1, 10, false, true, true),
            focus(0, 4, "node.one", "editor.one", 1, 10, true, false, true),
        }) {
            check(new ConsentOracle().proposeForLocalReview(f, "hello", NOW) == null, "refuse unsafe proposal");
            rejectAfterPrompt(f, ConsentOracle.Verdict.FOCUS_NOT_PROVEN);
        }
    }

    private static void staleAndDismissal() {
        for (long when : new long[] {NOW - 1, NOW + ConsentOracle.MAX_AGE_MS, NOW + 100_000}) {
            var oracle = new ConsentOracle();
            var p = fresh(oracle);
            expect(ConsentOracle.Verdict.STALE_TIME, oracle.modelLocalApproval(p.id(), ONE, when));
            expect(ConsentOracle.Verdict.NO_PENDING, oracle.modelLocalApproval(p.id(), ONE, NOW));
        }
        var oracle = new ConsentOracle();
        var p = fresh(oracle);
        oracle.dismiss();
        expect(ConsentOracle.Verdict.NO_PENDING, oracle.modelLocalApproval(p.id(), ONE, NOW));
        var expired = fresh(oracle);
        oracle.expireOnLocalTimer(NOW + ConsentOracle.MAX_AGE_MS);
        expect(ConsentOracle.Verdict.NO_PENDING, oracle.modelLocalApproval(expired.id(), ONE, NOW + ConsentOracle.MAX_AGE_MS));
        check(oracle.proposeForLocalReview(ONE, "new review", NOW + ConsentOracle.MAX_AGE_MS) != null,
              "expired preview does not block a new review");
    }

    private static void proposalIsNotApproval() {
        var oracle = new ConsentOracle();
        var p = fresh(oracle);
        check(oracle.proposeForLocalReview(ONE, "changed text", NOW) == null, "cannot replace a pending preview");
        expect(ConsentOracle.Verdict.WRONG_PROMPT, oracle.modelLocalApproval(UUID.randomUUID(), ONE, NOW));
        expect(ConsentOracle.Verdict.WOULD_ADMIT, oracle.modelLocalApproval(p.id(), ONE, NOW));
    }

    private static void boundedPlainText() {
        for (String s : new String[] {"", " ", "x\ny", "x\ry", "x\ty", "x\u2028y", "x\u202Ey", "\uD800",
                                       "a".repeat(ConsentOracle.MAX_TEXT_CODEPOINTS + 1)}) {
            check(new ConsentOracle().proposeForLocalReview(ONE, s, NOW) == null, "reject non-plain preview");
        }
        check(new ConsentOracle().proposeForLocalReview(ONE, "🙂".repeat(ConsentOracle.MAX_TEXT_CODEPOINTS), NOW) != null,
              "valid supplementary characters at the configured bound");
    }

    private static ConsentOracle.LocalPrompt fresh(ConsentOracle oracle) {
        var p = oracle.proposeForLocalReview(ONE, "안녕하세요 café 🙂", NOW);
        check(p != null, "missing expected pending preview");
        return p;
    }

    private static ConsentOracle.Focus focus(int display, int window, String node, String editor,
            long epoch, long generation, boolean unlocked, boolean editable, boolean proven) {
        return new ConsentOracle.Focus(ONE.app(), display, window, node, editor, epoch, generation, unlocked, editable, proven);
    }

    private static void rejectAfterPrompt(ConsentOracle.Focus changed, ConsentOracle.Verdict reason) {
        var oracle = new ConsentOracle();
        var p = fresh(oracle);
        expect(reason, oracle.modelLocalApproval(p.id(), changed, NOW + 1));
        expect(ConsentOracle.Verdict.NO_PENDING, oracle.modelLocalApproval(p.id(), ONE, NOW + 2));
    }

    private static void expect(ConsentOracle.Verdict expected, ConsentOracle.Verdict actual) {
        check(expected == actual, "expected " + expected + ", got " + actual);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
