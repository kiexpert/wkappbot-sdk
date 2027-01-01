package kr.kivilab.appbot.ui

import kr.kivilab.appbot.OwnerDbUpload
import kr.kivilab.appbot.ui.Rank15LocalExport.Problem
import kr.kivilab.appbot.ui.Rank15LocalExport.Result
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

/** The export's own rules with a stand-in for SQLite. Rank15LocalStorageAndroidProof runs the real copy on an emulator. */
class Rank15LocalExportTest {
    private lateinit var root: File
    private val bytes = ByteArray(5_000) { (it % 251).toByte() }
    private var copies = 0
    private val copying: (File, File) -> Long? = { from, to -> copies++; from.copyTo(to); 7L }

    @Before fun setUp() { root = Files.createTempDirectory("rank15-export-test").toFile().canonicalFile }
    @After fun tearDown() { root.deleteRecursively() }

    private fun database() = File(root, Rank15LocalCandidateSchema.DB_NAME).also { it.writeBytes(bytes) }
    private fun export(snapshot: (File, File) -> Long? = copying) = Rank15LocalExport(root, { 7L }, snapshot)
    private fun assertOnlyTheSourceIsLeft() {
        assertEquals(listOf(Rank15LocalCandidateSchema.DB_NAME), root.list()!!.toList())
        assertArrayEquals(bytes, File(root, Rank15LocalCandidateSchema.DB_NAME).readBytes())
    }

    @Test fun theOwnerGetsTheCopyAndItsRowCount() {
        database()
        val out = ByteArrayOutputStream()
        assertEquals(Result.Saved(7), export().save("place") { out })
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals("7행 저장 완료", Result.Saved(7).line())
        assertOnlyTheSourceIsLeft()
    }

    @Test fun withoutADatabaseNothingIsOpened() {
        assertEquals(Result.Failed(Problem.NO_DATABASE), export().save("place") { error("no place may be opened") })
        assertEquals(Result.Failed(Problem.NO_DATABASE), export().send("a/b") { _, _ -> error("nothing may be sent") })
        assertNull(export().rows())
        assertFalse(export().exists())
        assertEquals(0, copies)
        assertEquals(0, root.list()!!.size)
    }

    @Test fun aClosedPickerOrDialogMakesNoCopy() {
        database()
        assertEquals(Result.Cancelled, export().save(null as String?) { error("no place may be opened") })
        assertEquals(Result.Cancelled, export().send(null) { _, _ -> error("nothing may be sent") })
        assertEquals(0, copies)
        assertOnlyTheSourceIsLeft()
    }

    @Test fun thePrivateCopyIsRemovedAfterEveryFailure() {
        database()
        val full = object : OutputStream() { override fun write(b: Int): Unit = throw IOException("no space") }
        assertEquals(Result.Failed(Problem.WRITE_FAILED), export().save("place") { full })
        assertEquals(Result.Failed(Problem.WRITE_FAILED), export().save("place") { null })
        assertEquals(Result.Failed(Problem.COPY_FAILED),
            export { from, to -> from.copyTo(to); error("the copy broke") }.save("place") { error("no place may be opened") })
        assertEquals(Result.Failed(Problem.COPY_FAILED),
            export { _, _ -> null }.save("place") { error("no place may be opened") })
        assertOnlyTheSourceIsLeft()
    }

    @Test fun aCopyLeftByAKilledProcessGoesFirst() {
        database()
        File(root, Rank15LocalExport.STAGE + "old").also { it.mkdir() }.resolve("left.db").writeText("old")
        assertEquals(Result.Saved(7), export().save("place") { ByteArrayOutputStream() })
        assertOnlyTheSourceIsLeft()
    }

    @Test fun sendingUsesTheCopyAndRemovesItHoweverItEnds() {
        database()
        for (end in OwnerDbUpload.End.entries) {
            var sent: File? = null
            val result = export().send("a/b") { repo, file ->
                assertEquals("a/b", repo)
                assertArrayEquals(bytes, file.readBytes())
                assertNotEquals(root, file.parentFile)
                sent = file
                end
            }
            assertEquals(Result.Sent(7, end), result)
            assertFalse(sent!!.exists())
            assertTrue(result.line().isNotBlank())
        }
        assertEquals(Result.Sent(7, OwnerDbUpload.End.FAILED), export().send("a/b") { _, _ -> throw IOException() })
        assertOnlyTheSourceIsLeft()
    }

    /** A source check, as in [LiveModelTapOnlyTest]: the button file is the only way in, and the lock comes before both roads. */
    @Test fun onlyTheOwnersButtonsStartIt() {
        val main = File("src/main/java/kr/kivilab/appbot")
        val sources = main.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
        fun using(text: String) = sources.filter { text in it.readText() }.map { it.name }.sorted()
        assertEquals(listOf("Rank15ExportControls.kt"), using("Rank15LocalExport.of("))
        assertEquals(listOf("Rank15ExportControls.kt"), using("OwnerGitWorkspace.sendOwnerDb("))
        assertEquals(listOf("OwnerGitWorkspace.kt"), using("OwnerDbUpload.send("))
        assertEquals(listOf("HomeDictationCard.kt", "Rank15ExportControls.kt"), using("rememberRank15Export("))
        val controls = File(main, "ui/Rank15ExportControls.kt").readText()
        assertEquals(1, Regex("picker\\.launch\\(").findAll(controls).count())
        assertTrue(controls.substringAfter("val lockForSave").substringBefore("val lockForSend").contains("picker.launch("))
        assertTrue(controls.substringAfter("val lockForSend").substringBefore("fun confirm").contains("sendOwnerDb("))
        val exporting = File(main, "ui/Rank15LocalExport.kt").readText() + controls + File(main, "OwnerDbUpload.kt").readText()
        assertFalse(exporting.contains("Log."))
    }
}
