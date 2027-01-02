package kr.kivilab.appbot.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Official `.wkdec` import path (WkhushDecoderImport) path rules: workspace/SAF folder paths,
 * traversal and symlink refusals, bounded copy, tool argument validation.
 */
class WkhushDecoderImportPathTest {
    private fun tempDir(prefix: String): File = WkhushDecoderImportFixtures.tempDir(prefix)

    private fun packageBytes(version: Int = 1, labels: Int = 3, refs: Int = 5): ByteArray =
        WkhushDecoderImportFixtures.packageBytes(version, labels, refs)

    private fun releaseBytes(pkg: ByteArray, version: Int = 1): ByteArray = WkhushDecoderImportFixtures.releaseBytes(pkg, version)

    private fun sourceFolder(pkg: ByteArray, release: ByteArray): Pair<File, File> = WkhushDecoderImportFixtures.sourceFolder(pkg, release)

    @Test fun traversalAbsolutePathsAndSymlinksAreRefused() {
        WkhushDecoderStatus.reset()
        try {
            val root = tempDir("wkh-import-root")
            val home = tempDir("wkh-import-home")
            val outside = tempDir("wkh-import-outside")
            val pkg = packageBytes()
            File(outside, "package.wkdec").writeBytes(pkg)
            File(outside, "release.json").writeBytes(releaseBytes(pkg))
            File(home, "work").mkdirs()
            val factory = WkhushDecoderFixtures.FakeFactory()
            for (bad in listOf("../outside", "/etc", "work/../work", "a\\b", "work/./x", "work/ /x")) {
                val out = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, bad), factory)
                assertEquals(bad, "path_invalid", out.getString("last_error"))
            }
            // A symlinked folder inside the work folder is refused instead of followed.
            val link = File(home, "link")
            try {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
            } catch (_: Exception) {
                return
            }
            val viaLink = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "link"), factory)
            assertEquals("symlink_refused", viaLink.getString("last_error"))
            // A symlinked package file is refused too.
            val work = File(home, "work")
            File(work, "release.json").writeBytes(releaseBytes(pkg))
            try {
                Files.createSymbolicLink(File(work, "package.wkdec").toPath(), File(outside, "package.wkdec").toPath())
            } catch (_: Exception) {
                return
            }
            val viaFileLink = WkhushDecoderImport.install(root, WkhushDecoderImport.WorkspaceSource(home, "work"), factory)
            assertEquals("symlink_refused", viaFileLink.getString("last_error"))
            assertEquals(0, factory.createCalls)
        } finally {
            WkhushDecoderStatus.reset()
        }
    }


    @Test fun copyBoundedRefusesMoreThanTheCapAndRemovesThePartialFile() {
        val dir = tempDir("wkh-import-cap")
        val dest = File(dir, "tmp")
        try {
            WkhushDecoderImport.copyBounded(ByteArrayInputStream(ByteArray(64)), dest, 16)
            throw AssertionError("expected file_too_large")
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals("file_too_large", e.code)
        }
        assertFalse(dest.exists())
        WkhushDecoderImport.copyBounded(ByteArrayInputStream(ByteArray(16)), dest, 16)
        assertEquals(16L, dest.length())
    }


    @Test fun resolveWorkspaceDirResolvesNestedRealFoldersAndRefusesMissingOnes() {
        val home = tempDir("wkh-import-home")
        val nested = File(home, "work/sub").apply { mkdirs() }
        assertEquals(nested.canonicalFile, WkhushDecoderImport.resolveWorkspaceDir(home, "work/sub").canonicalFile)
        assertEquals(home.canonicalFile, WkhushDecoderImport.resolveWorkspaceDir(home, "").canonicalFile)
        try {
            WkhushDecoderImport.resolveWorkspaceDir(home, "work/missing")
            throw AssertionError("expected source_missing")
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals("source_missing", e.code)
        }
    }


    @Test fun parseRequestDefaultsAndValidatesTheToolArguments() {
        assertEquals(WkhushDecoderImport.Request("workspace", "", "documents"), WkhushDecoderImport.parseRequest(JSONObject()))
        assertEquals(WkhushDecoderImport.Request("workspace", "work", "documents"),
            WkhushDecoderImport.parseRequest(JSONObject().put("path", " work ")))
        assertEquals(WkhushDecoderImport.Request("saf", "Download/wkhush", "download"),
            WkhushDecoderImport.parseRequest(JSONObject().put("source", "SAF").put("path", "Download/wkhush").put("label", "Download")))
        for (bad in listOf(
            JSONObject().put("source", "http"),
            JSONObject().put("source", 3),
            JSONObject().put("path", 7),
            JSONObject().put("label", "../x"),
            JSONObject().put("label", ""),
            JSONObject().put("label", "a b"),
            JSONObject().put("label", "x".repeat(33)),
            JSONObject().put("extra", true),
        )) {
            assertNull(bad.toString(), WkhushDecoderImport.parseRequest(bad))
        }
    }


    @Test fun safPathValidatesSegmentsAndJoinsTheFileName() {
        assertEquals("work/package.wkdec", WkhushDecoderImport.safPath("work", "package.wkdec"))
        assertEquals("Download/wkhush/release.json", WkhushDecoderImport.safPath("Download/wkhush/", "release.json"))
        assertEquals("package.wkdec", WkhushDecoderImport.safPath("", "package.wkdec"))
        for (bad in listOf("/abs", "..", "a/../b", "a/./b", "a/ /b", "a\\b")) {
            try {
                WkhushDecoderImport.safPath(bad, "package.wkdec")
                throw AssertionError("expected path_invalid for $bad")
            } catch (e: WkhushDecoderContract.Refusal) {
                assertEquals(bad, "path_invalid", e.code)
            }
        }
    }

}
