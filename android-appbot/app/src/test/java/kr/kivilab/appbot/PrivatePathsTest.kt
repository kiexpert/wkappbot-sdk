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

    @Test fun anOrdinaryCommandOfShStillRuns() = none(files, "ls", "ls work", "cat work/home/work/notes.txt", "echo ok")
}
