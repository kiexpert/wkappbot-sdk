package kr.kivilab.appbot

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** `git file-edit` said one message for three different causes (native code 6); these rows say which one it is. */
class OwnerGitEditTest {
    @Test fun saysWhichPartOfAnEditWouldFail() {
        assertTrue(OwnerGitEdit.refusal("a.kt", "hello world".toByteArray(), "")!!.contains("OLD is empty"))
        assertTrue(OwnerGitEdit.refusal("a.kt", null, "x")!!.contains("not a file in the checkout"))
        assertTrue(OwnerGitEdit.refusal("a.kt", "hello world".toByteArray(), "missing")!!.contains("not found"))
        assertTrue(OwnerGitEdit.refusal("a.kt", "x = 1\nx = 1\n".toByteArray(), "x = 1")!!.contains("more than once"))
        assertNull(OwnerGitEdit.refusal("a.kt", "hello world".toByteArray(), "world"))
        assertNull(OwnerGitEdit.refusal("a.kt", "한글 파일\n".toByteArray(), "한글"))
    }

    @Test fun theToolSaysStatusUseAndTheLimits() {
        val verbs = File("src/main/java/kr/kivilab/appbot/HostCliVerbs.kt").readText()
        assertTrue(verbs.contains("git login | status | use OWNER/REPO | branch-create"))
        val workspace = File("src/main/java/kr/kivilab/appbot/OwnerGitWorkspace.kt").readText()
        assertTrue(workspace.contains("put(\"branch\", it)"))
        assertTrue(workspace.contains("Oversized text:"))
        assertTrue(workspace.contains("OwnerGitEdit.refusal("))
    }
}
