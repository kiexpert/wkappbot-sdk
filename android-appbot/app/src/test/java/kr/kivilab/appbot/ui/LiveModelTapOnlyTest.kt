package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Source check (Compose and Context are not on the JVM): the only optional download left is the
 * separate CAM++ speaker print model behind the owner's button. No streaming ASR word model is
 * fetched or loaded anywhere.
 */
class LiveModelTapOnlyTest {
    private val main = File("src/main/java/kr/kivilab/appbot")
    private val sources = main.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
    private fun using(text: String) = sources.filter { text in it.readText() }.map { it.name }.sorted()

    @Test fun theOnlyCallerIsTheOwnerTapAndItShowsThePercent() {
        assertEquals(listOf("DictationCanaryControls.kt"), using("DictationModelDownload.prepareSpeaker("))
        val row = File(main, "ui/DictationCanaryControls.kt").readText().substringAfter("fun DictationSpeakerDownloadRow()")
        val call = row.indexOf("DictationModelDownload.prepareSpeaker(")
        val tap = row.indexOf("TextButton(onClick")
        assertTrue("the download sits inside the button's onClick", tap in 0 until call && call < row.indexOf("}) { Text("))
        assertTrue(row.contains("$" + "running%"))
        assertTrue(row.contains("화자 구분 모델 받기 (약"))
    }

    @Test fun speakerModelIsTheOnlyOptionalPinAndSizedFromItsOwnBytes() {
        // 28,281,165 bytes CAM++ speaker print, rounded up to whole MB.
        assertEquals(28_281_165L, DictationCanaryModels.speaker.first.size)
        assertEquals(29L, DictationCanaryModels.megabytes(listOf(DictationCanaryModels.speaker)))
    }

    @Test fun nothingFetchesOrLoadsTheStreamingWordModel() {
        val download = File(main, "ui/DictationModelDownload.kt").readText()
        assertFalse(download.contains("prepareStreaming"))
        assertFalse(download.contains("DictationStreamEngine.load"))
        assertFalse(download.contains("DictationCanaryModels.stream"))
        assertFalse(download.contains("DictationCanaryModels.window"))
        assertEquals(listOf("DictationModelDownload.kt"), using("missing.all { ("))
        val setup = download.substringAfter("suspend fun prepare(context: Context)")
            .substringBefore("suspend fun speakerFiles")
        assertFalse(setup.contains("stream"))
        val auto = File(main, "ui/DictationAutoStartup.kt").readText()
        assertFalse(auto.contains("prepareSpeaker"))
        assertFalse(auto.contains("prepareStreaming"))
    }
}
