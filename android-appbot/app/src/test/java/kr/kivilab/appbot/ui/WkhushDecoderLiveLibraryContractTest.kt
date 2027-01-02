package kr.kivilab.appbot.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in live-library contract test: loads the real private core library
 * (`libwk_shorthand_jni.so`, built from the pinned core commit) by path and an opaque `.wkdec`
 * package handed in by path, then drives [WkhushDecoderNative] end to end:
 * `abiVersion` → `create` → `smoke` → `decodeSpan` → `lastError` → `close`.
 *
 * No native library, gallery bytes or speech data live in this repository, and the library is
 * loaded with `System.load(path)` only for this test (never added to `java.library.path`), so the
 * default unit suite keeps seeing no native decoder. The test is skipped unless the environment
 * names both inputs:
 *
 * ```
 * WKAPPBOT_WKDEC_LIVE_LIB      absolute path to libwk_shorthand_jni.so
 * WKAPPBOT_WKDEC_LIVE_PACKAGE  absolute path to a `.wkdec` package (opaque gallery)
 * ```
 *
 * Optional exact reference span for `decodeSpan`:
 * `WKAPPBOT_WKDEC_LIVE_SPAN="<comma-separated base15 codes>=<Hangul syllable>"` (e.g. `3447,9671=가`).
 */
class WkhushDecoderLiveLibraryContractTest {
    private companion object {
        const val LIB_ENV = "WKAPPBOT_WKDEC_LIVE_LIB"
        const val PACKAGE_ENV = "WKAPPBOT_WKDEC_LIVE_PACKAGE"
        const val SPAN_ENV = "WKAPPBOT_WKDEC_LIVE_SPAN"

        class Span(val codes: IntArray, val expect: String)

        fun spanSpec(): Span? {
            val raw = System.getenv(SPAN_ENV)?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val at = raw.indexOf('=')
            if (at <= 0 || at == raw.length - 1) {
                throw AssertionError("$SPAN_ENV must be <comma-separated codes>=<Hangul syllable>, got: $raw")
            }
            val codes = raw.substring(0, at).split(',').map { it.trim().toInt() }.toIntArray()
            val expect = raw.substring(at + 1)
            if (!WkhushDecoderContract.isHangulSyllable(expect)) {
                throw AssertionError("$SPAN_ENV expects one Hangul syllable, got: $expect")
            }
            return Span(codes, expect)
        }

        fun orthoCsv(manifest: WkdecManifest): String =
            manifest.smokeOrtho?.joinToString(",") { it ?: "" } ?: ""
    }

    private fun liveInputs(): Pair<File, File> {
        val libPath = System.getenv(LIB_ENV)?.trim()?.takeIf { it.isNotEmpty() }
        val pkgPath = System.getenv(PACKAGE_ENV)?.trim()?.takeIf { it.isNotEmpty() }
        assumeTrue("$LIB_ENV and $PACKAGE_ENV are not set: live-library contract test skipped",
            libPath != null && pkgPath != null)
        val lib = File(libPath!!)
        val pkg = File(pkgPath!!)
        assertTrue("$LIB_ENV is not a file: $libPath", lib.isFile)
        assertTrue("$PACKAGE_ENV is not a file: $pkgPath", pkg.isFile)
        return lib to pkg
    }

    /** decodeSpan always answers within the documented contract: bit0 exact, bit1 tied, bit2 decoded. */
    private fun assertSpanShape(out: LongArray) {
        val cp = out[0]
        if (cp == 0L) {
            assertTrue("no syllable means no decoded flag", (out[1] and 4L) == 0L)
        } else {
            assertTrue("decoded code point is a Hangul syllable: $cp", cp in 0xAC00L..0xD7A3L)
            assertTrue("a syllable carries the decoded flag", (out[1] and 4L) != 0L)
        }
        assertTrue("no flag bits outside exact|tied|decoded", (out[1] and 7L.inv()) == 0L)
    }

    @Test fun nativeContractRunsCreateSmokeDecodeSpanLastErrorClose() {
        val (lib, pkgFile) = liveInputs()
        System.load(lib.absolutePath)
        val pkg = WkdecPackageReader.read(pkgFile.readBytes())
        val manifest = pkg.manifest
        val span = spanSpec()

        // JNI symbol binding: a missing or misnamed entry point throws UnsatisfiedLinkError here.
        assertEquals(WkhushDecoderContract.ABI_VERSION, WkhushDecoderNative.abiVersion())

        val handle = WkhushDecoderNative.create(
            pkg.galleryBytes, manifest.config.canonicalLine(), manifest.labels, manifest.refs)
        if (handle == 0L) {
            fail("create refused the opaque package: ${WkhushDecoderNative.lastError()}")
        }
        try {
            assertEquals("create clears the previous error", "", WkhushDecoderNative.lastError())
            assertTrue("smoke failed: ${WkhushDecoderNative.lastError()}",
                WkhushDecoderNative.smoke(handle, manifest.smokeTokens, orthoCsv(manifest), manifest.smokeExpect))

            val out = LongArray(2)
            if (span != null) {
                assertTrue("decodeSpan failed: ${WkhushDecoderNative.lastError()}",
                    WkhushDecoderNative.decodeSpan(handle, span.codes, out))
                assertEquals("decoded syllable code point", span.expect[0].code.toLong(), out[0])
                assertTrue("decoded flag", (out[1] and 4L) != 0L)
                assertSpanShape(out)
            }
            // decodeSpan always answers within the host contract: Hangul syllable or none, never throws.
            val neutral = LongArray(2)
            assertTrue("decodeSpan returns a contract outcome",
                WkhushDecoderNative.decodeSpan(handle, intArrayOf(0), neutral))
            assertSpanShape(neutral)
            // A code above base15 (0x7FFF) and a too-short out array are refused with false.
            assertFalse(WkhushDecoderNative.decodeSpan(handle, intArrayOf(0x8000), LongArray(2)))
            assertFalse(WkhushDecoderNative.decodeSpan(handle, intArrayOf(0), LongArray(1)))
            // A null handle is a refusal, never a crash.
            assertFalse(WkhushDecoderNative.smoke(0L, manifest.smokeTokens, orthoCsv(manifest), manifest.smokeExpect))
            assertFalse(WkhushDecoderNative.decodeSpan(0L, intArrayOf(0), LongArray(2)))
        } finally {
            WkhushDecoderNative.close(handle)
        }
        // close(0) is a no-op.
        WkhushDecoderNative.close(0L)

        // lastError carries the fixed refusal code from the real engine.
        val badConfig = WkhushDecoderNative.create(
            pkg.galleryBytes, "codec=top3", manifest.labels, manifest.refs)
        assertEquals("bad config is refused", 0L, badConfig)
        assertEquals("config_invalid", WkhushDecoderNative.lastError())
        val badLabels = WkhushDecoderNative.create(
            pkg.galleryBytes, manifest.config.canonicalLine(), manifest.labels + 1, manifest.refs)
        assertEquals("gallery count mismatch is refused", 0L, badLabels)
        assertEquals("gallery_mismatch", WkhushDecoderNative.lastError())
    }
}
