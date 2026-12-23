package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GitHubArtifactSafSaveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val prefix = listOf("git", "actions", "save-artifact", "owner/project", "11", "--folder")
    private val query = GitHubArtifactSafSave.parse(prefix + listOf("downloads", "--file-name", "report.zip"))!!
    private var fetches = 0

    private fun fixture(): File = tmp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("hello.txt"))
            it.write(byteArrayOf(0, 127, 128.toByte(), 255.toByte()))
            it.closeEntry()
        }
    }
    private fun download(file: File): GitHubActionsArtifactDownload.Result.Archive {
        fetches++
        return GitHubActionsArtifactDownload.Result.Archive(file, query.artifact.fileName, file.length())
    }

    private class FakeFolder : GitHubArtifactSafSave.Folder {
        val names = linkedMapOf<String, String>()
        val files = linkedMapOf<String, ByteArray>()
        val deletes = mutableListOf<String>()
        var creates = 0
        var writes = 0
        var reads = 0
        var autoName: String? = null
        var createAlias: String? = null
        var corrupt = false
        var failWrite = false
        var failDelete = false
        var denied = false
        var concurrentDuplicate = false
        override fun children(): List<GitHubArtifactSafSave.Document> {
            if (denied) throw IOException("private provider path")
            return names.map { GitHubArtifactSafSave.Document(it.key, it.value) }
        }
        override fun createZip(name: String): String {
            creates++
            createAlias?.let { return it }
            if (concurrentDuplicate) {
                names["external-id"] = name
                files["external-id"] = byteArrayOf(33)
            }
            names["own-doc"] = autoName ?: name
            files["own-doc"] = byteArrayOf()
            return "own-doc"
        }
        override fun openWrite(id: String) = object : ByteArrayOutputStream() {
            init { writes++ }
            override fun close() {
                if (failWrite) throw IOException("private provider path")
                files[id] = if (corrupt) toByteArray().apply { this[0] = 42 } else toByteArray()
                super.close()
            }
        }
        override fun openRead(id: String): ByteArrayInputStream {
            reads++
            return ByteArrayInputStream(files.getValue(id))
        }
        override fun delete(id: String): Boolean {
            deletes += id
            if (failDelete) return false
            files.remove(id)
            return names.remove(id) != null
        }
    }

    @Test fun localDestinationIsRequiredAndStrictlyReadFromArgv() {
        assertEquals("downloads", query.folder)
        assertEquals("report.zip", query.artifact.fileName)
        assertEquals("artifact-11.zip", GitHubArtifactSafSave.parse(prefix + "documents")!!.artifact.fileName)
        for (argv in listOf(prefix, prefix + "other", prefix + "/downloads",
            prefix + listOf("downloads", "--file-name", "../report.zip"),
            prefix + listOf("downloads", "--token", "not-a-valid-argument"))) {
            assertNull(argv.toString(), GitHubArtifactSafSave.parse(argv))
        }
    }

    @Test fun binaryBytesAndSha256AreVerifiedAfterReopeningDeviceFile() {
        val folder = FakeFolder()
        val staged = fixture()
        val original = staged.readBytes()
        val r = GitHubArtifactSafSave.save(query, folder) { download(staged) }
        assertTrue(r.getBoolean("ok"))
        assertEquals("device-local", r.getString("destination"))
        assertEquals("report.zip", r.getString("path"))
        assertFalse(r.has("file_uri"))
        assertEquals(original.size.toLong(), r.getLong("size"))
        assertEquals(MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) }, r.getString("sha256"))
        assertEquals(1, folder.reads)
        assertArrayEquals(original, folder.files.getValue("own-doc"))
        assertFalse(staged.exists())
        assertTrue(folder.deletes.isEmpty())
    }

    @Test fun existingOrUnqueryableDestinationStopsBeforeDownload() {
        val exists = FakeFolder().apply { names["old"] = "REPORT.ZIP"; files["old"] = byteArrayOf(9) }
        val blocked = FakeFolder().apply { denied = true }
        for ((f, error) in listOf(exists to "artifact_file_exists", blocked to "artifact_destination_unreadable")) {
            val r = GitHubArtifactSafSave.save(query, f) { fail("must not fetch"); download(fixture()) }
            assertEquals(error, r.getString("error"))
            assertEquals(0, f.creates)
        }
        assertArrayEquals(byteArrayOf(9), exists.files.getValue("old"))
    }

    @Test fun duplicateAppearingDuringDownloadIsLeftIntact() {
        val folder = FakeFolder()
        val staged = fixture()
        val r = GitHubArtifactSafSave.save(query, folder) {
            folder.names["other"] = "report.zip"
            folder.files["other"] = byteArrayOf(13)
            download(staged)
        }
        assertEquals("artifact_file_exists", r.getString("error"))
        assertEquals(0, folder.creates)
        assertArrayEquals(byteArrayOf(13), folder.files.getValue("other"))
        assertFalse(staged.exists())
    }

    @Test fun autoRenameAndCreationRaceDeleteOnlyNewDocument() {
        for (folder in listOf(FakeFolder().apply { autoName = "report (1).zip" },
            FakeFolder().apply { concurrentDuplicate = true })) {
            val staged = fixture()
            val r = GitHubArtifactSafSave.save(query, folder) { download(staged) }
            assertEquals("artifact_name_changed", r.getString("error"))
            assertEquals(listOf("own-doc"), folder.deletes)
            assertEquals(0, folder.writes)
            if (folder.concurrentDuplicate) assertArrayEquals(byteArrayOf(33), folder.files.getValue("external-id"))
            assertFalse(staged.exists())
        }
    }

    @Test fun providerReturningKnownExistingIdNeverTruncatesOrDeletesIt() {
        val folder = FakeFolder().apply {
            names["old"] = "other-name.zip"
            files["old"] = byteArrayOf(46)
            createAlias = "old"
        }
        val staged = fixture()
        val r = GitHubArtifactSafSave.save(query, folder) { download(staged) }
        assertEquals("artifact_create_not_new", r.getString("error"))
        assertEquals(0, folder.writes)
        assertTrue(folder.deletes.isEmpty())
        assertArrayEquals(byteArrayOf(46), folder.files.getValue("old"))
        assertFalse(staged.exists())
    }

    @Test fun corruptedReadbackAndWriteErrorDeleteOnlyNewDocument() {
        for ((folder, error) in listOf(FakeFolder().apply { corrupt = true } to "artifact_verification_failed",
            FakeFolder().apply { failWrite = true } to "artifact_saf_io_error")) {
            val staged = fixture()
            val r = GitHubArtifactSafSave.save(query, folder) { download(staged) }
            assertEquals(error, r.getString("error"))
            assertEquals(listOf("own-doc"), folder.deletes)
            assertFalse(staged.exists())
        }
    }

    @Test fun providerCleanupFailureIsExplicitAndStagingStillCleared() {
        val folder = FakeFolder().apply { autoName = "automatic.zip"; failDelete = true }
        val staged = fixture()
        val r = GitHubArtifactSafSave.save(query, folder) { download(staged) }
        assertTrue(r.getBoolean("cleanup_pending"))
        assertFalse(r.getBoolean("ok"))
        assertEquals(listOf("own-doc"), folder.deletes)
        assertFalse(staged.exists())
    }

    @Test fun downloadDenialNeverCreatesAFileAndShowsOnlySafeStatus() {
        val folder = FakeFolder()
        val r = GitHubArtifactSafSave.save(query, folder) {
            GitHubActionsArtifactDownload.Result.Error("github_artifact_access_denied", "api", 403)
        }
        assertEquals("github_artifact_access_denied", r.getString("error"))
        assertEquals(403, r.getInt("http_status"))
        assertEquals(0, folder.creates)
    }
}
