import java.util.UUID;

/**
 * Portable protocol model ONLY. Outside all Android source sets; never imports an Android
 * input class, connects to a device, or exposes a callable app/MCP operation.
 */
final class ConsentOracle {
    static final long MAX_AGE_MS = 12_000;
    static final int MAX_TEXT_CODEPOINTS = 256;

    // A trusted on-device adapter would have to produce this record freshly. A remote request,
    // arbitrary app-provided extras, same package, or an IME connection alone cannot mint it.
    record Focus(String app, int display, int window, String nodeKey, String editorKey,
                 long connectionEpoch, long generation,
                 boolean unlocked, boolean ordinaryEditable, boolean bindingProven) {
        boolean usable() {
            return app != null && !app.isBlank() && display >= 0 && window >= 0 &&
                nodeKey != null && !nodeKey.isBlank() && editorKey != null && !editorKey.isBlank() &&
                connectionEpoch > 0 && generation > 0 && unlocked && ordinaryEditable && bindingProven;
        }
    }

    // For the trusted local overlay only. Do not serialize it into a remote request/token.
    record LocalPrompt(UUID id, String app, String nodeKey, String proposedPlainText) {
        @Override public String toString() { return "LocalPrompt[redacted]"; }
    }
    private record Pending(LocalPrompt prompt, Focus focus, long createdMs) {}
    enum Verdict { WOULD_ADMIT, NO_PENDING, WRONG_PROMPT, STALE_TIME, FOCUS_NOT_PROVEN, FOCUS_CHANGED }
    private Pending pending;

    // Model all transitions on one UI event loop. The proposal is only a preview, not approval.
    LocalPrompt proposeForLocalReview(Focus trustedFocus, String text, long nowMs) {
        expireOnLocalTimer(nowMs);
        if (pending != null || nowMs < 0 || trustedFocus == null ||
            !trustedFocus.usable() || !plainText(text)) return null;
        var prompt = new LocalPrompt(UUID.randomUUID(), trustedFocus.app(), trustedFocus.nodeKey(), text);
        pending = new Pending(prompt, trustedFocus, nowMs);
        return prompt;
    }

    void dismiss() { pending = null; }

    void expireOnLocalTimer(long nowMs) {
        if (pending != null && (nowMs < pending.createdMs() ||
            nowMs - pending.createdMs() >= MAX_AGE_MS)) dismiss();
    }

    // Simulated trusted local button only, not an MCP call. Nothing is sent or written even
    // for WOULD_ADMIT; the listed gating evidence must exist before wiring any real operation.
    Verdict modelLocalApproval(UUID id, Focus freshlyResolvedFocus, long nowMs) {
        var p = pending;
        if (p == null) return Verdict.NO_PENDING;
        if (!p.prompt().id().equals(id)) return Verdict.WRONG_PROMPT;
        pending = null; // Consume exactly once, including refusals.
        if (nowMs < p.createdMs() || nowMs - p.createdMs() >= MAX_AGE_MS) return Verdict.STALE_TIME;
        if (freshlyResolvedFocus == null || !freshlyResolvedFocus.usable()) return Verdict.FOCUS_NOT_PROVEN;
        if (!p.focus().equals(freshlyResolvedFocus)) return Verdict.FOCUS_CHANGED;
        return Verdict.WOULD_ADMIT;
    }

    private static boolean plainText(String text) {
        if (text == null || text.isBlank() || text.length() > 2 * MAX_TEXT_CODEPOINTS) return false;
        return text.codePointCount(0, text.length()) <= MAX_TEXT_CODEPOINTS && text.codePoints().noneMatch(cp -> {
            int type = Character.getType(cp);
            return Character.isISOControl(cp) || type == Character.FORMAT ||
                type == Character.SURROGATE || type == Character.LINE_SEPARATOR ||
                type == Character.PARAGRAPH_SEPARATOR;
        });
    }
}
