package kr.kivilab.appbot.ui

import java.io.File
import java.nio.file.Files

/** Shared builders for the official `.wkdec` import-path tests (temp folders, synthetic package + release pin). */
internal object WkhushDecoderImportFixtures {
    fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().also { it.deleteOnExit() }

    fun packageBytes(version: Int = 1, labels: Int = 3, refs: Int = 5): ByteArray =
        WkhushDecoderFixtures.wkdec(version, smokeTokens = intArrayOf(7, -32746, -32735), smokeExpect = "가", labels = labels, refs = refs)

    fun releaseBytes(pkg: ByteArray, version: Int = 1): ByteArray =
        WkhushStrictJson.canonical(WkhushDecoderFixtures.releasePin(pkg, version, manifestSha256 = null))

    fun sourceFolder(pkg: ByteArray, release: ByteArray): Pair<File, File> {
        val home = tempDir("wkh-import-home")
        val dir = File(home, "work").apply { mkdirs() }
        File(dir, WkhushDecoderContract.INCOMING_PACKAGE).writeBytes(pkg)
        File(dir, WkhushDecoderContract.INCOMING_RELEASE).writeBytes(release)
        return home to dir
    }
}
