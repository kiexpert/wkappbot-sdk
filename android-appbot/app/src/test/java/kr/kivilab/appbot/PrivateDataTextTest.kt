package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class PrivateDataTextTest {
    private fun refused(line: String) = CoreCommandGate.namesPrivateData(line, "a.b.app")

    @Test fun textThatNamesTheAppsDataIsRefused() {
        for (line in listOf("cat /data/data/a.b.app/shared_prefs/appbot.xml", "ls /data/user/0/a.b.app", "cat /data/user_de/10/a.b.app/x",
                "cd /data/data/a.b.app/files && cat y", "cat ../../shared_prefs/x", "ls ../databases",
                "cd /data/data/a.b.app && cat shared_prefs/appbot.xml", "cat ../shared_prefs/appbot.xml",
                "cd ../..; cat shared_prefs/appbot.xml", "cd .. && cd .. && cat shared_prefs/appbot.xml", "cd ..\ncd ..\ncat shared_prefs/x",
                "cd ..;ls databases", "cd \"..\" && cat './shared_prefs/x'"))
            assertTrue(line, refused(line))
    }

    @Test fun aCheckThatThrowsRefusesWithASentence() {
        for (fault in listOf<() -> Boolean>({ throw ExceptionInInitializerError() }, { throw NoClassDefFoundError() },
                { throw IllegalStateException() }))
            assertTrue(CoreCommandGate.privateRefusal(fault)!!.startsWith("WKAppBot harness refused"))
        assertNull(CoreCommandGate.privateRefusal { false })
    }

    @Test fun ordinaryPathsWithSimilarWordsPass() {
        for (line in listOf("cat my_shared_prefs.txt", "ls shared_prefs_backup", "cat notes-shared_prefs.md", "ls Documents/databases",
                "cat databases.csv", "grep -r shared_prefs app/src", "ls project/res/shared_prefs", "cat shared_prefs.xml",
                "cd .. && grep -r x project/res/shared_prefs", "cd ..; cat notes/databases.md", "echo wait... shared_prefs",
                "ls /data/data/a.b.application", "cat /data/data/a.b.app/files/work/x", "ls /data/local/tmp"))
            assertFalse(line, refused(line))
    }
}
