package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** A source check (Compose and Context are not on the JVM): the live word model is fetched only from the owner's button. */
class LiveModelTapOnlyTest {
    private val main = File("src/main/java/kr/kivilab/appbot")
    private val sources = main.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
    private fun using(text: String) = sources.filter { text in it.readText() }.map { it.name }.sorted()

    @Test fun theOnlyCallerIsTheTapAndItShowsThePercent() {
        assertEquals(listOf("DictationCanaryControls.kt"), using("DictationModelDownload.prepareStreaming("))
        val row = File(main, "ui/DictationCanaryControls.kt").readText().substringAfter("fun DictationStreamDownloadRow()")
        val call = row.indexOf("DictationModelDownload.prepareStreaming(")
        val tap = row.indexOf("TextButton(onClick")
        assertTrue("the download sits inside the button's onClick", tap in 0 until call && call < row.indexOf("}) { Text("))
        assertTrue(row.contains("$" + "running%"))
    }

    @Test fun aMissingSpeakerModelIsRecognizedAsSuch() {
        // Model compares by identity: the button's name and the download percent compare entries of these lists
        assertEquals(listOf(DictationCanaryModels.speaker) + DictationCanaryModels.window,
            DictationCanaryModels.live - DictationCanaryModels.stream.toSet())
        assertTrue(DictationCanaryModels.live.any { it.first == DictationCanaryModels.stream[0].first })
    }

    @Test fun nothingElseFetchesTheStreamModel() {
        // the files' addresses are read by the downloader alone, and the dictation setup never touches them
        assertEquals(listOf("DictationModelDownload.kt"), using("missing.all { (model, source)"))
        val setup = File(main, "ui/DictationModelDownload.kt").readText().substringAfter("suspend fun prepare(context: Context)")
            .substringBefore("suspend fun liveFiles")
        assertFalse(setup.contains("stream"))
        assertFalse(File(main, "ui/DictationAutoStartup.kt").readText().contains("prepareStreaming"))
    }
}
