package kr.kivilab.appbot.ui

import java.io.ByteArrayOutputStream
import java.net.URI
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationModelDownloadTest {
    private val abc = "abc".toByteArray()
    private val model = OfflineWhisperSession.Model(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    @Test fun singlePinnedMultilingualConfiguration() {
        val pinned = DictationCanaryModels
        assertEquals(190_085_487L, pinned.asr.size)
        assertEquals("ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", pinned.asr.sha256)
        assertEquals(885_098L, pinned.vad.size)
        assertEquals("2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987", pinned.vad.sha256)
        assertEquals("ggml-small-q5_1.bin", pinned.asrSource.path.substringAfterLast('/'))
        assertEquals("ggml-silero-v6.2.0.bin", pinned.vadSource.path.substringAfterLast('/'))
        assertTrue(DictationModelDownload.allowed(pinned.asrSource))
        assertTrue(DictationModelDownload.allowed(pinned.vadSource))
        // Default startup (wkhush-only) needs only the Silero VAD detector; whisper.cpp is opt-in only.
        assertEquals(listOf(pinned.vad), pinned.defaultRequired)
        assertEquals(listOf(pinned.asr, pinned.vad), pinned.externalAsrRequired)
        assertEquals(1L, pinned.downloadMegabytes)
        assertEquals(191L, pinned.externalAsrDownloadMegabytes)
    }

    @Test fun defaultRequiredExcludesWhisperAsrModel() {
        val pinned = DictationCanaryModels
        assertTrue(pinned.asr !in pinned.defaultRequired)
        assertTrue(pinned.vad in pinned.defaultRequired)
        assertEquals(DictationAsrPolicy.Mode.WKHUSH_ONLY, DictationAsrPolicy.mode(false))
        assertEquals(DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN, DictationAsrPolicy.mode(true))
        assertFalse(DictationAsrPolicy.needsWhisperAsrModel(DictationAsrPolicy.Mode.WKHUSH_ONLY))
        assertTrue(DictationAsrPolicy.needsWhisperAsrModel(DictationAsrPolicy.Mode.EXTERNAL_ASR_OPT_IN))
        assertTrue(DictationAsrPolicy.needsVadModel(DictationAsrPolicy.Mode.WKHUSH_ONLY))
    }

    @Test fun onlyTrustedHttpsEndpoints() {
        assertTrue(DictationModelDownload.allowed(URI("https://huggingface.co/a")))
        assertTrue(DictationModelDownload.allowed(URI("https://us.aws.cdn.hf.co/model")))
        for (bad in listOf("http://huggingface.co/x", "https://huggingface.co.evil.test/x",
            "https://user@huggingface.co/x", "https://huggingface.co:444/x", "file:///app/model",
            "https://notcdn.hf.co/x")) {
            assertFalse(DictationModelDownload.allowed(URI(bad)))
        }
    }

    @Test fun exactModelPassesAndPreservesBytes() {
        val out = ByteArrayOutputStream()
        assertTrue(DictationModelDownload.verify(abc.inputStream(), model, out))
        assertArrayEquals(abc, out.toByteArray())
    }

    @Test fun shortExtraAndCorruptBodiesFail() {
        for (bad in listOf("ab", "abcd", "abd")) {
            assertFalse(DictationModelDownload.verify(bad.byteInputStream(), model))
        }
    }
}
