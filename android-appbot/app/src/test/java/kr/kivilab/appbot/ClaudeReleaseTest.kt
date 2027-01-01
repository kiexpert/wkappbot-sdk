package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPOutputStream

class ClaudeReleaseTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tgz(vararg entries: Pair<String, ByteArray>): ByteArray {
        val raw = ByteArrayOutputStream()
        for ((name, body) in entries) {
            val h = ByteArray(512)
            name.toByteArray(Charsets.US_ASCII).copyInto(h, 0)
            "%011o".format(body.size).toByteArray(Charsets.US_ASCII).copyInto(h, 124)
            h[156] = '0'.code.toByte()
            "ustar".toByteArray(Charsets.US_ASCII).copyInto(h, 257)
            raw.write(h); raw.write(body); raw.write(ByteArray((512 - body.size % 512) % 512))
        }
        raw.write(ByteArray(1024))
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(raw.toByteArray()) }
        return gz.toByteArray()
    }

    private fun sha512Hex(b: ByteArray) = MessageDigest.getInstance("SHA-512").digest(b).joinToString("") { "%02x".format(it) }
    private fun integrity(hex: String) = "sha512-" + Base64.getEncoder().encodeToString(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    private val tarball = "https://registry.npmjs.org/@anthropic-ai/claude-code-linux-arm64-android/-/claude-code-linux-arm64-android-2.1.358.tgz"

    private fun latest(androidVersion: String? = null, appVersion: String = "2.1.358"): String {
        val deps = mutableListOf(
            "\"@anthropic-ai/claude-code-linux-x64\":\"$appVersion\"",
            "\"@anthropic-ai/claude-code-linux-arm64\":\"$appVersion\"",
            "\"@anthropic-ai/claude-code-linux-arm64-musl\":\"$appVersion\"")
        if (androidVersion != null) deps += "\"@anthropic-ai/claude-code-linux-arm64-android\":\"$androidVersion\""
        return "{\"name\":\"@anthropic-ai/claude-code\",\"version\":\"$appVersion\",\"optionalDependencies\":{${deps.joinToString(",")}}}"
    }

    @Test fun theRealLatestReleaseShapeWithNoAndroidDependencyIsRefusedHonestly() {
        // The shape of registry.npmjs.org/@anthropic-ai/claude-code/latest on 2027-01-01 (2.1.358): eight platform packages, none Android.
        val real = "{\"name\":\"@anthropic-ai/claude-code\",\"version\":\"2.1.358\",\"optionalDependencies\":{" +
            "\"@anthropic-ai/claude-code-linux-x64\":\"2.1.358\",\"@anthropic-ai/claude-code-win32-x64\":\"2.1.358\"," +
            "\"@anthropic-ai/claude-code-darwin-x64\":\"2.1.358\",\"@anthropic-ai/claude-code-linux-arm64\":\"2.1.358\"," +
            "\"@anthropic-ai/claude-code-win32-arm64\":\"2.1.358\",\"@anthropic-ai/claude-code-darwin-arm64\":\"2.1.358\"," +
            "\"@anthropic-ai/claude-code-linux-x64-musl\":\"2.1.358\",\"@anthropic-ai/claude-code-linux-arm64-musl\":\"2.1.358\"}}"
        val un = ClaudeRelease.parseLatest(real) as ClaudeRelease.Latest.Unavailable
        assertEquals("android_native_not_published", un.code); assertEquals("2.1.358", un.appVersion)
        assertTrue(un.platforms.contains("linux-arm64")); assertFalse(un.platforms.any { it.contains("android") })
        val why = ClaudeRelease.describe(un.code)
        assertTrue(why.contains("no Android native build")); assertTrue(why.contains("nothing was downloaded"))
        assertFalse(why.contains("http"))
    }

    @Test fun anAndroidDependencyMakesTheBuildInstallableWithThatVersion() {
        val ready = ClaudeRelease.parseLatest(latest(androidVersion = "2.1.359")) as ClaudeRelease.Latest.Ready
        assertEquals("2.1.358", ready.appVersion); assertEquals("2.1.359", ready.packageVersion)
    }

    @Test fun malformedMetadataIsRefusedWithoutGuessing() {
        assertEquals("registry_metadata_invalid", (ClaudeRelease.parseLatest("not json") as ClaudeRelease.Latest.Unavailable).code)
        assertEquals("registry_metadata_invalid", (ClaudeRelease.parseLatest("{\"optionalDependencies\":{}}") as ClaudeRelease.Latest.Unavailable).code)
        assertEquals("registry_metadata_invalid",
            (ClaudeRelease.parseLatest(latest(androidVersion = "../evil")) as ClaudeRelease.Latest.Unavailable).code)
    }

    @Test fun theUrlsAreTheRegistryEndpointsForTheWrapperAndTheAndroidPackage() {
        assertEquals("https://registry.npmjs.org/@anthropic-ai/claude-code/latest", ClaudeRelease.latestUrl)
        assertEquals("https://registry.npmjs.org/@anthropic-ai/claude-code-linux-arm64-android/2.1.358", ClaudeRelease.packageUrl("2.1.358"))
    }

    @Test fun thePackageMetadataGivesTheTarballAndASha512Integrity() {
        val hex = "ab".repeat(64)
        val json = "{\"version\":\"2.1.358\",\"dist\":{\"tarball\":\"$tarball\",\"integrity\":\"${integrity(hex)}\"}}"
        val ok = ClaudeRelease.parsePackage(json) as ClaudeRelease.Parsed.Ok
        assertEquals(tarball, ok.manifest.url); assertEquals(hex, ok.manifest.sha512); assertEquals("2.1.358", ok.manifest.version)
    }

    @Test fun anotherHostPlainHttpOrAnotherPathIsRefused() {
        val i = integrity("00".repeat(64))
        fun pkg(url: String) = "{\"version\":\"1\",\"dist\":{\"tarball\":\"$url\",\"integrity\":\"$i\"}}"
        assertEquals("url_rejected", (ClaudeRelease.parsePackage(pkg("https://evil.example/@anthropic-ai/claude-code-linux-arm64-android/-/a.tgz")) as ClaudeRelease.Parsed.Bad).code)
        assertEquals("url_rejected", (ClaudeRelease.parsePackage(pkg("http://registry.npmjs.org/@anthropic-ai/claude-code-linux-arm64-android/-/a.tgz")) as ClaudeRelease.Parsed.Bad).code)
        assertEquals("url_rejected", (ClaudeRelease.parsePackage(pkg("https://registry.npmjs.org/@anthropic-ai/claude-code-linux-arm64/-/a.tgz")) as ClaudeRelease.Parsed.Bad).code)
        assertEquals("url_rejected", (ClaudeRelease.parsePackage(pkg("https://registry.npmjs.org/@anthropic-ai/claude-code-linux-arm64-android/-/../x.tgz")) as ClaudeRelease.Parsed.Bad).code)
        assertTrue(ClaudeRelease.validUrl(tarball))
        assertEquals("integrity_malformed", (ClaudeRelease.parsePackage("{\"dist\":{\"tarball\":\"$tarball\",\"integrity\":\"sha1-abc\"}}") as ClaudeRelease.Parsed.Bad).code)
        assertEquals("package_metadata_invalid", (ClaudeRelease.parsePackage("{}") as ClaudeRelease.Parsed.Bad).code)
    }

    @Test fun theNpmEntryNameIsExtractedAndAVerifiedDigestIsRequired() {
        val archive = tgz("package/package.json" to "{}".toByteArray(), "package/claude" to "elf-bytes".toByteArray())
        val m = AgyRelease.Manifest("2.1.358", tarball, sha512Hex(archive))
        val dest = java.io.File(tmp.root, "claude")
        val r = ClaudeRelease.install(m, ByteArrayInputStream(archive), dest) as AgyRelease.Installed.Ok
        assertEquals("elf-bytes", dest.readText()); assertEquals(9L, r.bytes); assertTrue(dest.canExecute())
        assertFalse(java.io.File(tmp.root, "claude.part").exists())

        val wrong = AgyRelease.Manifest("2.1.358", tarball, "0".repeat(128))
        val dest2 = java.io.File(tmp.root, "claude2")
        assertEquals("digest_mismatch", (ClaudeRelease.install(wrong, ByteArrayInputStream(archive), dest2) as AgyRelease.Installed.Failed).code)
        assertFalse(dest2.exists())

        // agy's own entry name does not count for the Claude package
        val noEntry = tgz("package/other" to "x".toByteArray())
        val m3 = AgyRelease.Manifest("2.1.358", tarball, sha512Hex(noEntry))
        assertEquals("entry_missing", (ClaudeRelease.install(m3, ByteArrayInputStream(noEntry), java.io.File(tmp.root, "claude3")) as AgyRelease.Installed.Failed).code)
    }

    @Test fun everyFailureCodeHasAPlainSentence() {
        for (code in listOf("registry_unreachable", "package_metadata_unreachable", "package_metadata_invalid", "url_rejected",
            "integrity_malformed", "digest_mismatch", "entry_missing", "packed_too_large", "unpacked_too_large",
            "rename_failed", "archive_http_503", "install_failed_IOException", "invalid_version")) {
            val text = ClaudeRelease.describe(code)
            assertTrue(code, text.isNotBlank() && text.contains("nothing was installed"))
            assertFalse(code, text.contains("http://") || text.contains("https://"))
        }
    }

    private class FakeSource(val texts: Map<String, String>, val archive: ByteArray = ByteArray(0), val status: Int = 200) : ClaudeRelease.Source {
        val asked = mutableListOf<String>()
        val opened = mutableListOf<String>()
        override fun text(url: String, max: Int): String? { asked += url; return texts[url] }
        override fun open(url: String): Pair<Int, java.io.InputStream?> { opened += url; return status to (if (status == 200) ByteArrayInputStream(archive) else null) }
    }

    @Test fun noAndroidDependencyRefusesBeforeAnyArchiveIsOpened() {
        val dest = java.io.File(tmp.root, "claude")
        val src = FakeSource(mapOf(ClaudeRelease.latestUrl to latest()))
        assertEquals("android_native_not_published", (ClaudeRelease.installFromRegistry(dest, src) as AgyRelease.Installed.Failed).code)
        assertEquals(listOf(ClaudeRelease.latestUrl), src.asked)
        assertTrue("the tarball URL is never opened", src.opened.isEmpty()); assertFalse(dest.exists())
    }

    @Test fun anUnreachableRegistryOrAPinnedVersionIsHandledBeforeAnythingElse() {
        val dest = java.io.File(tmp.root, "claude")
        assertEquals("registry_unreachable", (ClaudeRelease.installFromRegistry(dest, FakeSource(emptyMap())) as AgyRelease.Installed.Failed).code)
        val src = FakeSource(emptyMap())
        assertEquals("invalid_version", (ClaudeRelease.installFromRegistry(dest, src, "../evil") as AgyRelease.Installed.Failed).code)
        assertTrue(src.asked.isEmpty())
        val pinned = FakeSource(mapOf(ClaudeRelease.versionUrl("2.1.358") to latest()))
        assertEquals("android_native_not_published", (ClaudeRelease.installFromRegistry(dest, pinned, "2.1.358") as AgyRelease.Installed.Failed).code)
        assertEquals(listOf("https://registry.npmjs.org/@anthropic-ai/claude-code/2.1.358"), pinned.asked)
    }

    @Test fun anAndroidReleaseIsReadVerifiedAndInstalledEndToEnd() {
        val archive = tgz("package/claude" to "elf-bytes".toByteArray())
        val meta = "{\"version\":\"2.1.358\",\"dist\":{\"tarball\":\"$tarball\",\"integrity\":\"${integrity(sha512Hex(archive))}\"}}"
        val src = FakeSource(mapOf(
            ClaudeRelease.latestUrl to latest(androidVersion = "2.1.358"),
            ClaudeRelease.packageUrl("2.1.358") to meta), archive)
        val dest = java.io.File(tmp.root, "claude")
        val r = ClaudeRelease.installFromRegistry(dest, src) as AgyRelease.Installed.Ok
        assertEquals("elf-bytes", dest.readText()); assertEquals(9L, r.bytes); assertTrue(dest.canExecute())
        assertEquals(listOf(ClaudeRelease.latestUrl, ClaudeRelease.packageUrl("2.1.358")), src.asked)
        assertEquals(listOf(tarball), src.opened)
        assertEquals("archive_http_503", (ClaudeRelease.installFromRegistry(java.io.File(tmp.root, "c2"), FakeSource(src.texts, archive, 503)) as AgyRelease.Installed.Failed).code)
    }
}
