package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class AgyReleaseTest {
    @get:Rule val tmp = TemporaryFolder()

    private val good = "https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-1/android-arm/cli_android_arm64.tar.gz"
    private val sha = "9aa1b708783fe366e88b275c5bcfad0be29860e1b21bdb5e2e785a883f5af02bfed51e62b6fb4e79cd47af617ccbfa8974096efde271b38125ba9bd1d51651fc"

    private fun manifest(url: String = good, digest: String = sha) =
        "{\n  \"version\": \"1.6.4\",\n  \"url\": \"$url\",\n  \"sha512\": \"$digest\"\n}"

    /** A ustar header block (name, size in octal, type flag, magic); enough for AgyRelease, which does not verify checksums. */
    private fun header(name: String, size: Int, type: Char = '0'): ByteArray {
        val h = ByteArray(512)
        name.toByteArray(Charsets.US_ASCII).copyInto(h, 0)
        "%011o".format(size).toByteArray(Charsets.US_ASCII).copyInto(h, 124)
        h[156] = type.code.toByte()
        "ustar".toByteArray(Charsets.US_ASCII).copyInto(h, 257)
        return h
    }

    /** A gzip-compressed tar holding [entries] (name to bytes) in the given order. */
    private fun tgz(vararg entries: Pair<String, ByteArray>): ByteArray {
        val raw = ByteArrayOutputStream()
        for ((name, body) in entries) {
            raw.write(header(name, body.size))
            raw.write(body)
            raw.write(ByteArray((512 - body.size % 512) % 512))
        }
        raw.write(ByteArray(1024))
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(raw.toByteArray()) }
        return gz.toByteArray()
    }

    private fun sha512Hex(b: ByteArray) = MessageDigest.getInstance("SHA-512").digest(b).joinToString("") { "%02x".format(it) }

    private fun manifestOf(archive: ByteArray): AgyRelease.Manifest =
        (AgyRelease.parseManifest(manifest(digest = sha512Hex(archive))) as AgyRelease.Parsed.Ok).manifest

    @Test fun aGoodManifestParsesAndItsDigestIsLowerCased() {
        val ok = AgyRelease.parseManifest(manifest(digest = sha.uppercase())) as AgyRelease.Parsed.Ok
        assertEquals("1.6.4", ok.manifest.version); assertEquals(good, ok.manifest.url); assertEquals(sha, ok.manifest.sha512)
    }

    @Test fun aWrongHostIsRefused() {
        val bad = AgyRelease.parseManifest(manifest("https://storage.googleapis.com.evil.example/antigravity-public/a.tar.gz")) as AgyRelease.Parsed.Bad
        assertEquals("url_rejected", bad.code)
        assertEquals("url_rejected", (AgyRelease.parseManifest(manifest("https://example.test/antigravity-public/a.tar.gz")) as AgyRelease.Parsed.Bad).code)
    }

    @Test fun plainHttpAndAWrongPathAreRefused() {
        assertFalse(AgyRelease.validUrl("http://storage.googleapis.com/antigravity-public/a.tar.gz"))
        assertFalse(AgyRelease.validUrl("https://storage.googleapis.com/other-bucket/a.tar.gz"))
        assertFalse(AgyRelease.validUrl("https://storage.googleapis.com/antigravity-public/../secret.tar.gz"))
        assertTrue(AgyRelease.validUrl(good))
    }

    @Test fun aDigestThatIsNotA128HexStringIsRefused() {
        assertEquals("sha512_malformed", (AgyRelease.parseManifest(manifest(digest = "abc")) as AgyRelease.Parsed.Bad).code)
        assertEquals("manifest_fields_missing", (AgyRelease.parseManifest("{\"version\": \"1\"}") as AgyRelease.Parsed.Bad).code)
    }

    @Test fun aGoodArchiveInstallsTheEntryAndLeavesNoTemporaryName() {
        val archive = tgz("antigravity" to "binary-bytes".toByteArray())
        val dest = tmp.newFile("antigravity")
        val r = AgyRelease.install(manifestOf(archive), ByteArrayInputStream(archive), dest) as AgyRelease.Installed.Ok
        assertEquals("binary-bytes", dest.readText()); assertEquals(12L, r.bytes)
        assertFalse(java.io.File(dest.parentFile, "antigravity.part").exists()); assertTrue(dest.canExecute())
    }

    @Test fun aRenameThatFailsLeavesWhatWasThere() {
        val archive = tgz("antigravity" to "binary-bytes".toByteArray())
        val dest = tmp.newFolder("antigravity") // a file cannot be renamed over a folder, so the last step fails
        val r = AgyRelease.install(manifestOf(archive), ByteArrayInputStream(archive), dest)
        assertEquals("rename_failed", (r as AgyRelease.Installed.Failed).code)
        assertTrue(dest.isDirectory); assertFalse(java.io.File(tmp.root, "antigravity.part").exists())
    }

    @Test fun aBadDigestLeavesNoFileAndNoTemporaryName() {
        val archive = tgz("antigravity" to "binary-bytes".toByteArray())
        val wrong = (AgyRelease.parseManifest(manifest(digest = "0".repeat(128))) as AgyRelease.Parsed.Ok).manifest
        val dest = java.io.File(tmp.root, "antigravity")
        val r = AgyRelease.install(wrong, ByteArrayInputStream(archive), dest)
        assertEquals("digest_mismatch", (r as AgyRelease.Installed.Failed).code)
        assertFalse(dest.exists()); assertFalse(java.io.File(tmp.root, "antigravity.part").exists())
    }

    @Test fun anEntryWithAPathOrADotDotNameIsSkippedNeverUsedAsAPath() {
        val archive = tgz("bin/antigravity" to "x".toByteArray(), "../antigravity" to "y".toByteArray(), "other" to "z".toByteArray())
        val dir = tmp.newFolder("install")
        val dest = java.io.File(dir, "antigravity")
        val r = AgyRelease.install(manifestOf(archive), ByteArrayInputStream(archive), dest)
        assertEquals("entry_missing", (r as AgyRelease.Installed.Failed).code)
        assertFalse(dest.exists()); assertFalse(java.io.File(tmp.root, "antigravity").exists())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test fun anArchiveOverThePackedLimitIsRefusedAndLeavesNothing() {
        val archive = tgz("antigravity" to ByteArray(4096) { 7 })
        val dest = java.io.File(tmp.root, "antigravity")
        val r = AgyRelease.install(manifestOf(archive), ByteArrayInputStream(archive), dest, maxPacked = 64L)
        assertEquals("packed_too_large", (r as AgyRelease.Installed.Failed).code)
        assertFalse(dest.exists()); assertFalse(java.io.File(tmp.root, "antigravity.part").exists())
    }

    @Test fun anEntryOverTheUnpackedLimitIsRefusedAndLeavesNothing() {
        val archive = tgz("antigravity" to ByteArray(4096) { 7 })
        val dest = java.io.File(tmp.root, "antigravity")
        val r = AgyRelease.install(manifestOf(archive), ByteArrayInputStream(archive), dest, maxUnpacked = 1024L)
        assertEquals("unpacked_too_large", (r as AgyRelease.Installed.Failed).code)
        assertFalse(dest.exists()); assertFalse(java.io.File(tmp.root, "antigravity.part").exists())
    }

    @Test fun aTruncatedArchiveIsRefusedAndLeavesNothing() {
        val archive = tgz("antigravity" to ByteArray(8192) { 1 })
        val cut = archive.copyOf(archive.size / 2)
        val dest = java.io.File(tmp.root, "antigravity")
        val r = AgyRelease.install(manifestOf(archive), ByteArrayInputStream(cut), dest)
        assertTrue(r is AgyRelease.Installed.Failed)
        assertFalse(dest.exists()); assertFalse(java.io.File(tmp.root, "antigravity.part").exists())
    }
}
