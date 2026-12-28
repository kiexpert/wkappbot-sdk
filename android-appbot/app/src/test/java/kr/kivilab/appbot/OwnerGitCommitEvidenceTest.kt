package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * The commit-msg evidence gate of the phone Git preflight (port of kih .githooks/lib/commit-evidence.sh).
 * PARITY: every row of [rows] was run through the REAL hook script on 2026-12-19 (kih main, with a stub `wkappbot skill read` that knows one skill,
 * "known-skill", whose body contains the line "Step 2: exact quote lives here."); `exit` is the script's exit code (0 = pass, 1 = refused).
 * The app must refuse exactly when the hook refuses, and its refusal line must name the gate.
 */
class OwnerGitCommitEvidenceTest {
    private val pf = OwnerGitPreflight.parse(File("src/main/assets/owner-git-rules.json").readText())!!
    private val ev = "wkappbot skill read known-skill --keep 'exact quote lives here'"
    private val wrongEv = "wkappbot skill read known-skill --keep 'not in the skill'"
    // the hook's stub skill source: only known-skill exists and it contains that one sentence
    private val stub = OwnerGitCommitEvidence.QuoteVerifier { id, quote -> id == "known-skill" && "Step 1: the bake must pass.\nStep 2: exact quote lives here.\n".contains(quote) }

    private data class Row(val name: String, val message: String, val exit: Int)
    private val rows = listOf(
        Row("no claim word", "Fix typo in README", 0),
        Row("claim without evidence", "Tests passed on the emulator", 1),
        Row("claim with a verified quote", "Build verified.\n$ev", 0),
        Row("claim with a quote that is not in the skill", "Build verified.\n$wrongEv", 1),
        Row("skill auto-commit", "chore(skill): everything verified", 0),
        Row("claim in the second paragraph only", "Add feature\n\nIt works now", 1),
        Row("claim only in a comment line", "# verified in a comment\nFix typo", 0),
        Row("claim word only inside an evidence line", "Update docs\nwkappbot skill read proto-to-live-wiring --keep 'x'", 0),
        Row("claim word in capitals", "VERIFIED loudly", 1),
        Row("evidence for an unknown skill", "Fix\n\nBuild verified.\nwkappbot skill read unknown-skill --keep 'exact quote lives here'", 1),
        Row("claim word beside a skill edit line (not line 1)", "Change\nwkappbot skill edit thing verified", 1),
    )

    @Test fun theAppRefusesExactlyWhenTheHookRefuses() {
        for (r in rows) {
            val got = pf.check("commit", "kiexpert/app", "b", "a.txt", "x".toByteArray(), message = r.message, verifier = stub)
            assertEquals("${r.name}: hook exit ${r.exit}, app said $got", r.exit == 1, got != null)
            if (got != null) assertTrue("${r.name}: refusal must name the gate: $got", got.startsWith("[commit-evidence] REFUSED"))
        }
    }

    @Test fun anUnverifiableQuoteFailsClosedOnThePhone() {
        // the phone has no skill store: even a correctly cited claim is refused rather than trusted
        val got = pf.check("commit", "kiexpert/app", "b", "a.txt", "x".toByteArray(), message = "Build verified.\n$ev")
        assertNotNull(got); assertTrue(got!!.startsWith("[commit-evidence] REFUSED"))
        assertNull(pf.check("commit", "kiexpert/app", "b", "a.txt", "x".toByteArray(), message = "Fix typo in README"))
    }

    @Test fun aCommitWithNoMessageCannotBeJudged() =
        assertNotNull(pf.check("commit", "kiexpert/app", "b", "a.txt", "x".toByteArray()))

    @Test fun otherVerbsAreNotJudgedByTheMessageGate() {
        assertNull(pf.check("file-write", "kiexpert/app", "b", "a.txt", "x".toByteArray()))
        assertNull(pf.check("push", "kiexpert/app", "b", null, null))
    }

    @Test fun theWorkspacePassesTheCommitMessageToTheGate() {
        val src = File("src/main/java/kr/kivilab/appbot/OwnerGitWorkspace.kt").readText()
        assertTrue(src.contains("message = if (operation == 3) value else null"))
    }
}
