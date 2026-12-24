package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class PrivateDataTextTest {
    private fun refused(line: String) = CoreCommandGate.namesPrivateData(line, "a.b.app")

    @Test fun textThatNamesTheAppsDataIsRefused() {
        for (line in listOf("cat /data/data/a.b.app/shared_prefs/appbot.xml", "ls /data/user/0/a.b.app", "cat /data/user_de/10/a.b.app/x",
                "cd /data/data/a.b.app/files && cat y", "cat ../../shared_prefs/x", "ls ../databases",
                "cd /data/data/a.b.app && cat shared_prefs/appbot.xml", "cat ../shared_prefs/appbot.xml"))
            assertTrue(line, refused(line))
    }

    @Test fun ordinaryPathsWithSimilarWordsPass() {
        for (line in listOf("cat my_shared_prefs.txt", "ls shared_prefs_backup", "cat notes-shared_prefs.md", "ls Documents/databases",
                "cat databases.csv", "grep -r shared_prefs app/src", "ls project/res/shared_prefs", "cat shared_prefs.xml",
                "ls /data/data/a.b.application", "cat /data/data/a.b.app/files/work/x", "ls /data/local/tmp"))
            assertFalse(line, refused(line))
    }
}
