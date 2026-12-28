package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SystemCaBundleTest {
    private val pemA = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
    private val pemB = "-----BEGIN CERTIFICATE-----\nBBBB\n-----END CERTIFICATE-----\n"
    private val pemC = "-----BEGIN CERTIFICATE-----\nCCCC\n-----END CERTIFICATE-----\n"

    private fun folder(name: String): File = Files.createTempDirectory(name).toFile()

    private fun cert(dir: File, name: String, text: String): File = File(dir, name).apply { writeText(text) }

    // ---- rows kept from V49 ----

    @Test fun writesOneBundleFromTheSourceFolderInNameOrder() {
        val source = folder("source")
        cert(source, "b.0", pemB)
        cert(source, "a.0", pemA)
        val target = File(folder("certs"), "system-ca.pem")

        SystemCaBundle.write(target, source)

        val text = target.readText()
        assertEquals(2, Regex("BEGIN CERTIFICATE").findAll(text).count())
        assertTrue(text.indexOf("AAAA") < text.indexOf("BBBB"))
    }

    @Test fun anUnreadableCertificateFileIsSkipped() {
        val source = folder("source")
        cert(source, "a.0", pemA)
        val locked = cert(source, "b.0", pemB)
        locked.setReadable(false)
        // a root account reads a file whatever its mode, so the case can only run when this account is refused
        Assume.assumeFalse(locked.canRead())
        val target = File(folder("certs"), "system-ca.pem")

        SystemCaBundle.write(target, source)

        val text = target.readText()
        assertTrue(text.contains("AAAA"))
        assertFalse(text.contains("BBBB"))
    }

    @Test fun theBundleIsRebuiltWhenAFileIsAddedOrChanged() {
        val source = folder("source")
        cert(source, "a.0", pemA)
        val files = folder("files")
        val first = SystemCaBundle.ensure(files, source)!!.readText()
        assertFalse(first.contains("BBBB"))

        cert(source, "b.0", pemB)
        val afterAdd = SystemCaBundle.ensure(files, source)!!.readText()
        assertTrue(afterAdd.contains("BBBB"))

        val changed = cert(source, "a.0", pemC)
        changed.setLastModified(System.currentTimeMillis() + 5_000)
        val afterChange = SystemCaBundle.ensure(files, source)!!.readText()
        assertTrue(afterChange.contains("CCCC"))
        assertFalse(afterChange.contains("AAAA"))
    }

    @Test fun theBundleIsWrittenByRenameAndNoTemporaryFileIsLeft() {
        val source = folder("source")
        cert(source, "a.0", pemA)
        val dir = folder("certs")
        SystemCaBundle.write(File(dir, "system-ca.pem"), source)

        assertEquals(listOf("system-ca.pem"), dir.listFiles().orEmpty().map { it.name })
    }

    // ---- rows ported from W50 ----

    @Test fun anEmptyFirstFolderFallsThrough() {
        val empty = folder("empty")
        val second = folder("second")
        cert(second, "b.pem", pemB)
        val target = File(folder("certs"), "system-ca.pem")

        assertTrue(SystemCaBundle.write(target, listOf(empty, second)))

        assertTrue(target.readText().contains("BBBB"))
    }

    @Test fun aFirstFolderWithFilesButNoCertificateFallsThrough() {
        val junk = folder("junkfirst")
        cert(junk, "readme.txt", "no certificates here\n")
        cert(junk, "notes.txt", "still none\n")
        val second = folder("goodsecond")
        cert(second, "b.pem", pemB)
        val target = File(folder("certs"), "system-ca.pem")

        assertTrue(SystemCaBundle.write(target, listOf(junk, second)))

        assertTrue(target.readText().contains("BBBB"))
    }

    @Test fun theFirstFolderWithACertificateWins() {
        val first = folder("first")
        cert(first, "a.pem", pemA)
        val second = folder("second")
        cert(second, "b.pem", pemB)
        val target = File(folder("certs"), "system-ca.pem")

        SystemCaBundle.write(target, listOf(first, second))

        val text = target.readText()
        assertTrue(text.contains("AAAA"))
        assertFalse(text.contains("BBBB"))
    }

    @Test fun textAroundACertificateIsDropped() {
        val source = folder("noisy")
        cert(source, "a.pem", "Bag Attributes\nsecret text\n" + pemA + "trailing words\n")
        val target = File(folder("certs"), "system-ca.pem")

        SystemCaBundle.write(target, source)

        val text = target.readText()
        assertTrue(text.contains("AAAA"))
        assertFalse(text.contains("secret text"))
        assertFalse(text.contains("trailing words"))
        assertFalse(text.contains("Bag Attributes"))
    }

    @Test fun noCertificateGivesNullAndWritesNothing() {
        val junk = folder("junk")
        cert(junk, "readme.txt", "no certificates here\n")
        val files = folder("files")

        assertNull(SystemCaBundle.ensure(files, listOf(junk), build = "app-1"))

        val certs = File(files, "certs")
        assertEquals(emptyList<String>(), certs.listFiles().orEmpty().map { it.name })
    }

    @Test fun noCertificateGivesNoCertificateVariables() {
        val junk = folder("junk")
        cert(junk, "readme.txt", "no certificates here\n")
        val bundle = SystemCaBundle.ensure(folder("files"), listOf(junk), build = "app-1")

        assertTrue(SystemCaBundle.environmentFor(bundle).isEmpty())
    }

    @Test fun aBundleGivesBothCertificateVariables() {
        val source = folder("source")
        cert(source, "a.0", pemA)
        val bundle = SystemCaBundle.ensure(folder("files"), listOf(source), build = "app-1")!!

        val env = SystemCaBundle.environmentFor(bundle)

        assertEquals(bundle.path, env["SSL_CERT_FILE"])
        assertEquals(bundle.path, env["NODE_EXTRA_CA_CERTS"])
    }

    @Test fun theSameStampDoesNotWriteAgainAndAnAppOrSystemUpdateDoes() {
        val source = folder("source")
        val original = cert(source, "a.0", pemA)
        val mtime = original.lastModified()
        val files = folder("files")
        SystemCaBundle.ensure(files, listOf(source), build = "app-1")

        // same folder signature and same build: the bundle is kept even when a file was replaced
        cert(source, "a.0", pemC).setLastModified(mtime)
        val kept = SystemCaBundle.ensure(files, listOf(source), build = "app-1")!!.readText()
        assertTrue(kept.contains("AAAA"))
        assertFalse(kept.contains("CCCC"))

        // a new app build or a new system update rewrites it
        val rewritten = SystemCaBundle.ensure(files, listOf(source), build = "app-2")!!.readText()
        assertTrue(rewritten.contains("CCCC"))
        assertFalse(rewritten.contains("AAAA"))
    }
}
