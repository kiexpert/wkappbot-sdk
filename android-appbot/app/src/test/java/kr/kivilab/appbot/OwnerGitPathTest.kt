package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class OwnerGitPathTest {
    @Test fun normalSourceFilesAndExtensionlessFilesAreAccepted() {
        for (name in listOf("src/a/SettingsScreen.kt", "Makefile", ".github/workflows/build.yml", "문서/작업 내용.md"))
            assertTrue(name, OwnerGitPath.valid(name))
    }
    @Test fun outsideAndGitMetadataPathsAreRejected() {
        for (name in listOf("../a", "/etc/passwd", "dir/../../a", "dir//a", "dir/.", ".git/config",
            "dir/.GiT/config", "a\\b", "a\u0000b", "dir/")) assertFalse(name, OwnerGitPath.valid(name))
    }
}
