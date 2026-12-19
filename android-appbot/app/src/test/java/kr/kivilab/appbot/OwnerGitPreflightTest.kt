package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class OwnerGitPreflightTest {
    // Obviously fake fixtures, assembled at runtime so no scanner sees a token literal.
    private val ghp = "ghp_" + "x".repeat(36)
    private val pem = "-----BEGIN " + "RSA PRIVATE KEY-----\nAAAA\n"
    private val rules = File("src/main/assets/owner-git-rules.json").readText()
    private val pf = OwnerGitPreflight.parse(rules)!!
    private fun w(file: String, text: String) = pf.check("file-write", "kiexpert/app", "b", file, text.toByteArray())

    // RED on main: a token in file-write content, a key in a committed file, a push to the wrong owner.
    @Test fun tokenInFileWriteIsRefused() {
        val r = w("notes.txt", "token=$ghp")
        assertNotNull(r); assertFalse("must not echo the secret", r!!.contains(ghp))
    }
    @Test fun privateKeyInCommittedFileIsRefused() =
        assertNotNull(pf.check("commit", "kiexpert/app", "b", "k.pem", pem.toByteArray(), message = "Add the key"))
    @Test fun pushToWrongOwnerIsRefused() =
        assertNotNull(pf.check("push", "someoneelse/app", "b", null, null))
    @Test fun otherTokenFamiliesAreRefused() {
        for (t in listOf("github_pat_" + "A".repeat(30), "sk-ant-" + "a".repeat(30), "AKIA" + "A".repeat(16),
            "xoxb-" + "1".repeat(12))) assertNotNull(t.take(8), w("a.txt", "x $t y"))
    }
    @Test fun nonAsciiPs1AndBomAreRefusedButOtherExtensionsPass() {
        assertNotNull(w("a.ps1", "caf\u00e9"))
        assertNotNull(pf.check("file-write", "kiexpert/app", "b", "a.ps1", byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 65)))
        assertNull(w("a.md", "caf\u00e9"))
    }
    @Test fun failClosed() {
        assertNull(OwnerGitPreflight.parse(null)); assertNull(OwnerGitPreflight.parse("{"))
        assertNotNull(pf.check("commit", "kiexpert/app", "b", "a.txt", null))
        assertNotNull(pf.check("push", null, "b", null, null))
        assertNotNull(pf.check("push", "noslash", "b", null, null))
    }
    // Controls.
    @Test fun ordinaryAsciiFileCommits() = assertNull(pf.check("commit", "kiexpert/app", "b", "src/A.kt", "fun a() = 1\n".toByteArray(), message = "Add A"))
    @Test fun allowedPushPasses() {
        assertNull(pf.check("push", "kiexpert/wkappbot-sdk", "feature", null, null))
        assertNull(pf.check("push", "KiExpert/x", "main", null, null)) // main push allowed today; kept
    }
    @Test fun preflightRunsBeforeNativeOperation() {
        val src = File("src/main/java/kr/kivilab/appbot/OwnerGitWorkspace.kt").readText()
        val p = src.indexOf("OwnerGitPreflight"); val n = src.indexOf("nativeOperation(operation, inputs)")
        assertTrue(p in 0 until n)
    }
}
