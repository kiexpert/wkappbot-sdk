package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The app's record folder is private however a command spells the way to it, and ordinary files still open. */
class PrivatePathsTest {
    private val files: File = Files.createTempDirectory("files").toFile().canonicalFile
    private val home = File(files, "work/home")
    private val work = File(home, "work")

    init {
        File(files, "sessions/client").mkdirs()
        File(files, "sessions/client/s.jsonl").writeText("{}\n")
        File(work, "sessions").mkdirs() // an ordinary folder of the user that happens to have the name
        File(work, "notes.txt").writeText("x\n")
    }

    private fun refused(line: String, start: File) = PrivatePaths.names(line, start, home, files)
    private fun all(start: File, vararg lines: String) = lines.forEach { assertTrue(it, refused(it, start)) }
    private fun none(start: File, vararg lines: String) = lines.forEach { assertFalse(it, refused(it, start)) }

    // `sh` starts in files/
    @Test fun shReachesItByName() = all(files,
        "cat sessions/client/s.jsonl", "ls sessions/client", "grep -r user sessions", "cat ./sessions/client/s.jsonl",
        "cat sess*/client/*.jsonl", "cat 'sess'ions/client/s.jsonl", "cat se\\ssions/client/s.jsonl")

    // `exec` starts in files/work/home/work
    @Test fun execReachesItByTheWayUp() = all(work,
        "cat ../../../sessions/client/s.jsonl", "grep -r user ../../../sessions", "cat \$HOME/../../sessions/client/s.jsonl",
        "cat \"\${HOME}\"/../../sessions/client/s.jsonl", "cat ~/../../sessions/client/s.jsonl",
        "cat \$PWD/../../../sessions/client/s.jsonl", "cd .. && cd .. && cd .. && cat sessions/client/s.jsonl",
        "cd ../../..; ls sessions", "cat ../../../s*/client/s.jsonl", "tar c ../../../sessions")

    @Test fun theFullPathIsPrivateToo() = all(work, "cat ${files.path}/sessions/client/s.jsonl")

    @Test fun pythonTextIsReadTheSameWay() = all(work,
        "open('../../../sessions/client/s.jsonl').read()",
        "import os\np = os.path.join(os.environ['HOME'], '..', '..', 'sessions')\nprint(os.listdir(p))")

    @Test fun aLinkIsFollowed() {
        assumeTrue(runCatching { Files.createSymbolicLink(File(work, "old").toPath(), File(files, "sessions").toPath()) }.isSuccess)
        all(work, "cat old/client/s.jsonl")
    }

    @Test fun ordinaryFilesStillOpen() = none(work,
        "cat notes.txt", "ls", "ls .. ", "cat ./notes.txt", "cat sessions/mine.txt", "ls sessions", "echo sessions are fine",
        "cat ../notes.txt", "cat \$HOME/notes.txt", "python3 -c 'sessions = []; print(sessions)'", "grep -r sessions .",
        "cat ../../../sessions.md", "ls /data/local/tmp")

    @Test fun aRecursiveReadFromAboveIsRefused() {
        all(files, "grep -r word .", "grep -rn word", "grep -nR word", "grep --recursive word .", "find . -name '*.jsonl'", "find",
            "rg word", "ls -R", "cp -a . work/copy", "zip -r out.zip .", "echo a && grep -r word .", "sh -c 'grep -r word .'",
            "bash -c \"find . -name x\"", "ls work | xargs grep -r word .", "timeout 5 grep -r word .")
        all(work, "tar c ../../..", "grep -r word ../../..", "cd ../../.. && grep -r word .", "cd ../../..; find . -type f",
            "find / -name x", "cp -r \$HOME/../.. copy", "tar czf out.tgz ../../..")
    }

    @Test fun aRecursiveReadInsideTheWorkFolderStillRuns() {
        none(work, "grep -r word .", "grep -rn word", "find . -name '*.kt'", "find", "ls -R", "rg word", "tar c .",
            "cp -r . copy", "cp -r src ../copy", "zip -r out.zip .", "du -a ../../..", "ls", "ls ..", "grep word ../notes.txt")
        none(files, "ls", "ls ..", "ls work", "grep -r word work", "find work -name '*.kt'", "grep word work/home/work/notes.txt",
            "du -s .", "cd work && grep -r word .")
    }

    @Test fun anOrdinaryCommandOfShStillRuns() = none(files, "ls", "ls work", "cat work/home/work/notes.txt", "echo ok")
    @Test fun ordinaryGlobWithMoreThan256MatchesIsNotTruncated() {
        val bulk = File(work, "bulk").apply { mkdirs() }
        repeat(300) { File(bulk, "sample-$it.txt").createNewFile() }
        assertEquals(300, PrivatePaths.walk(bulk, "*.txt").size)
        assertFalse(PrivatePaths.names("ls bulk/*.txt", work, home, files))
        assertFalse(PrivatePaths.names("ls bulk", work, home, files, PrivatePaths.WalkBudget(0)))
    }
    @Test fun nonmatchingDirectoryEntriesConsumeSharedBudget() {
        val bulk = File(work, "ordinary").apply { mkdirs() }
        repeat(8) { File(bulk, "sample-$it.txt").createNewFile() }
        assertTrue(PrivatePaths.names("ls ordinary/*.bin", work, home, files, PrivatePaths.WalkBudget(4)))
        assertFalse(PrivatePaths.names("ls ordinary/*.bin", work, home, files, PrivatePaths.WalkBudget(40)))
        assertTrue(runCatching { PrivatePaths.walk(bulk, "*.bin", PrivatePaths.WalkBudget(4)) }.isFailure)
        assertTrue(PrivatePaths.names("ls ordinary/*.bin ordinary/*.dat", work, home, files, PrivatePaths.WalkBudget(15)))
        assertFalse(PrivatePaths.names("ls ordinary/*.bin ordinary/*.dat", work, home, files, PrivatePaths.WalkBudget(80)))
    }
    @Test fun missingOrNonDirectoryGlobRemainsEmpty() {
        assertTrue(PrivatePaths.walk(work, "missing/*.txt").isEmpty())
        assertTrue(PrivatePaths.walk(work, "notes.txt/*.txt").isEmpty())
    }
    @Test fun deniedDirectoryOnlyCountsAsEmptyForSameAuthorityOpen() {
        val open: (java.nio.file.Path) -> java.nio.file.DirectoryStream<java.nio.file.Path> = {
            throw java.nio.file.AccessDeniedException("synthetic")
        }
        val command = "ls ordinary/*.txt"
        assertEquals(PrivatePaths.Verdict.CLEAR, PrivatePaths.verdict(command, work, home, files, PrivatePaths.WalkBudget(allowDeniedOpen = true, opener = open)))
        assertEquals(PrivatePaths.Verdict.UNVERIFIED, PrivatePaths.verdict(command, work, home, files, PrivatePaths.WalkBudget(opener = open)))
        val broken: (java.nio.file.Path) -> java.nio.file.DirectoryStream<java.nio.file.Path> = { throw java.io.IOException("synthetic") }
        assertEquals(PrivatePaths.Verdict.UNVERIFIED, PrivatePaths.verdict(command, work, home, files, PrivatePaths.WalkBudget(allowDeniedOpen = true, opener = broken)))
    }
    @Test fun iteratorDeniedAfterOpenIsNotAnEmptyExpansion() {
        val open: (java.nio.file.Path) -> java.nio.file.DirectoryStream<java.nio.file.Path> = {
            object : java.nio.file.DirectoryStream<java.nio.file.Path> {
                override fun close() {}
                override fun iterator(): MutableIterator<java.nio.file.Path> = object : MutableIterator<java.nio.file.Path> {
                    override fun hasNext(): Boolean = throw java.nio.file.DirectoryIteratorException(java.nio.file.AccessDeniedException("synthetic"))
                    override fun next(): java.nio.file.Path = throw NoSuchElementException()
                    override fun remove() = throw UnsupportedOperationException()
                }
            }
        }
        assertEquals(PrivatePaths.Verdict.UNVERIFIED, PrivatePaths.verdict("ls ordinary/*.txt", work, home, files, PrivatePaths.WalkBudget(allowDeniedOpen = true, opener = open)))
    }
    @Test fun limitHasOwnDiagnosticAndStillRefuses() {
        val verdict = PrivatePaths.verdict("ls ordinary/*.txt", work, home, files, PrivatePaths.WalkBudget(0))
        assertEquals(PrivatePaths.Verdict.LIMIT, verdict)
        val msg = CoreCommandGate.privatePathRefusal { verdict }
        assertTrue(msg!!.contains("narrow the path"))
        assertNotEquals(CoreCommandGate.privatePathRefusal { PrivatePaths.Verdict.MATCH }, msg)
        assertNotEquals(CoreCommandGate.privatePathRefusal { PrivatePaths.Verdict.UNVERIFIED }, msg)
        assertNull(CoreCommandGate.privatePathRefusal { PrivatePaths.Verdict.CLEAR })
    }
}
