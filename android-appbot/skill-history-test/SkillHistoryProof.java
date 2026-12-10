import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import kr.kivilab.appbot.skillhistory.LocalSkillGit;
import kr.kivilab.appbot.skillhistory.SkillMerge;

public final class SkillHistoryProof {
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    public static void main(String... args) throws Exception {
        Path root = Path.of(args[0]);
        var repo = new LocalSkillGit(root.resolve("installed"), "app/fixture");
        var original = bytes("{\"id\":\"app/fixture\",\"steps\":[\"original\"]}");
        var edit = bytes("{\"id\":\"app/fixture\",\"steps\":[\"edited locally\"]}");
        var first = repo.save(null, original);
        var second = repo.save(first, edit);
        check(!first.equals(second), "different edit creates a commit");
        check(repo.save(second, edit).equals(second), "same bytes are idempotent");
        check(Arrays.equals(repo.load().bytes(), edit), "new instance retrieves exact bytes");
        var copy = repo.load().bytes();
        copy[0] = 1;
        check(Arrays.equals(repo.load().bytes(), edit), "read cannot mutate stored data");
        try { repo.save(first, original); throw new AssertionError("stale save accepted"); }
        catch (IOException expected) { check(expected.getMessage().contains("changed"), "stale failure"); }
        check(repo.load().head.equals(second), "stale save leaves current head untouched");
        try { new LocalSkillGit(root, "../other"); throw new AssertionError("invalid ID accepted"); }
        catch (IllegalArgumentException expected) { /* expected */ }
        try { repo.save(second, new byte[LocalSkillGit.MAX_SNAPSHOT+1]); throw new AssertionError("oversized save accepted"); }
        catch (IOException expected) { /* expected */ }

        var base = Map.of("title", "\"A\"", "body", "\"Original\"", "tag", "\"remove\"");
        var local = Map.of("title", "\"Updated catalog\"", "body", "\"Original\"", "tag", "\"remove\"");
        var incoming = Map.of("title", "\"A\"", "body", "\"My local edit\"");
        var merged = SkillMerge.merge(base, local, incoming);
        check(merged.conflicts.isEmpty(), "independent fields merge");
        check(merged.fields.equals(Map.of("title", "\"Updated catalog\"", "body", "\"My local edit\"")),
              "local title, incoming body and deletion survive");
        var secondRestore = SkillMerge.merge(base, merged.fields, incoming);
        check(secondRestore.fields.equals(merged.fields) && secondRestore.conflicts.isEmpty(), "repeat is idempotent");

        var conflict = SkillMerge.merge(base, Map.of("body", "\"Phone edit\""), incoming);
        check(conflict.conflicts.keySet().equals(java.util.Set.of("body")), "same field gets one conflict");
        check(conflict.fields.get("body").equals("\"Phone edit\""), "current field is retained");
        check(conflict.conflicts.get("body").incoming.equals("\"My local edit\""), "backup version is retained");
        var explicitNull = SkillMerge.merge(Map.of(), Map.of(), Map.of("new", "null"));
        check(explicitNull.fields.containsKey("new"), "JSON null differs from absent");

        var fresh = new LocalSkillGit(root.resolve("fresh-install"), "app/fixture");
        check(fresh.load() == null, "fresh installation starts without internal edits");
        var restored = fresh.save(null, repo.load().bytes());
        check(restored.equals(fresh.save(restored, edit)), "repeat restore produces no commit");
        check(Arrays.equals(fresh.load().bytes(), edit), "exported edit restored byte-for-byte");
        check(repo.load().head.equals(second), "restoring doesn't mutate original history");
        System.out.println("PASS: local history, stale-save rejection, repeat restore, independent edits, deletion and conflict preservation");
    }
}
