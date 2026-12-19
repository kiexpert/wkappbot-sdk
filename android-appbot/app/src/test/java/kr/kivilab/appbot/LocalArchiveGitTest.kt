package kr.kivilab.appbot

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LocalArchiveGitTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun readableByNativeGitAndRecoversSequenceAfterReopen() {
        val repo = File(tmp.root, "notebook.git")
        val a = LocalArchiveGit(repo)
        assertEquals(0L, a.position())
        a.append(1, """{"text":"회의록 첫 기록","source":"android_notification"}""", 1_700_000_000_000)
        a.append(3, """{"text":"보충 내용","source":"accessibility_viewport"}""", 1_700_000_001_000)
        val reopened = LocalArchiveGit(repo)
        assertEquals(3L, reopened.position())
        assertThrows(IllegalStateException::class.java) { reopened.append(3, "not a new event", 0) }
        assertEquals("true", git(repo, "rev-parse", "--is-bare-repository"))
        assertEquals("2", git(repo, "rev-list", "--count", "HEAD"))
        assertTrue(git(repo, "show", "HEAD:event.json").contains("보충 내용"))
        assertTrue(git(repo, "show", "HEAD^:event.json").contains("회의록 첫 기록"))
        assertEquals("", git(repo, "remote"))
        git(repo, "fsck", "--strict")
    }

    @Test fun failedPayloadBeforeRefChangeCannotEraseExistingHistory() {
        val repo = File(tmp.root, "notebook.git")
        val a = LocalArchiveGit(repo)
        a.append(1, "first", 1_700_000_000_000)
        val hash = git(repo, "rev-parse", "HEAD")
        val objects = File(repo, "objects")
        val oldObjects = File(repo, "oldobjects")
        check(objects.renameTo(oldObjects))
        objects.writeText("fixture excludes writes")
        assertThrows(Exception::class.java) { a.append(2, "second", 1_700_000_000_000) }
        check(objects.delete())
        check(oldObjects.renameTo(objects))
        assertEquals(hash, git(repo, "rev-parse", "HEAD"))
        assertEquals(1L, a.position())
        a.append(2, "second", 1_700_000_000_000)
        assertEquals(2L, a.position())
        assertEquals("second", git(repo, "show", "HEAD:event.json"))
    }

    private fun git(repo: File, vararg args: String): String {
        val p = ProcessBuilder(listOf("git", "--git-dir=${repo.absolutePath}") + args)
            .redirectErrorStream(true).start()
        val output = p.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, p.waitFor())
        return output.trim()
    }
}
