package kr.kivilab.appbot.ui

import java.io.ByteArrayOutputStream
import java.net.URI
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationModelDownloadTest {
    private val abc = "abc".toByteArray()
    private val model = OfflineWhisperSession.Model(3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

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
