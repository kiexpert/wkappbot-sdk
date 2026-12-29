package kr.kivilab.appbot

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's `wkappbot` broker: one request's arguments, the read-only catalogue verbs only, and nothing that runs a program. */
class CliBrokerTest {
    private fun request(vararg args: String): ByteArray =
        ByteArrayOutputStream().apply { args.forEach { write(it.toByteArray(Charsets.UTF_8)); write(0) }; write(0) }.toByteArray()

    @Test fun argsAreReadUntilTheEmptyArgument() {
        assertEquals(listOf("skill", "read", "demo"), CliBroker.readArgs(ByteArrayInputStream(request("skill", "read", "demo"))))
        assertEquals(emptyList<String>(), CliBroker.readArgs(ByteArrayInputStream(request())))
        assertEquals(listOf("reflex", "push branch"), CliBroker.readArgs(ByteArrayInputStream(request("reflex", "push branch"))))
    }

    @Test fun aCutOrOversizeRequestIsRefused() {
        assertNull(CliBroker.readArgs(ByteArrayInputStream("skill\u0000read\u0000x\u0000".toByteArray()))) // no closing empty argument
        assertNull(CliBroker.readArgs(ByteArrayInputStream("skill\u0000re".toByteArray())))
        assertNull(CliBroker.readArgs(ByteArrayInputStream(request("skill", "x".repeat(100))), limit = 50))
        assertNull(CliBroker.readArgs(ByteArrayInputStream(request(*Array(70) { "a" }))))
    }

    @Test fun onlyTheReadOnlyCatalogueVerbsReachTheCatalogue() {
        val calls = mutableListOf<List<String>>()
        val catalogue: (List<String>) -> Pair<String, Boolean>? = { calls.add(it); "# ${it.joinToString(" ")}" to false }
        assertEquals("# skill read demo" to false, CliBroker.answer(listOf("skill", "read", "demo"), catalogue))
        assertEquals("# reflex push branch" to false, CliBroker.answer(listOf("reflex", "push", "branch"), catalogue))
        assertEquals(listOf(listOf("skill", "read", "demo"), listOf("reflex", "push", "branch")), calls)
    }

    @Test fun everyOtherVerbIsRefusedWithoutReachingAnything() {
        val calls = mutableListOf<List<String>>()
        val catalogue: (List<String>) -> Pair<String, Boolean>? = { calls.add(it); "never" to false }
        for (argv in listOf(
            listOf("a11y", "click", "Settings"), listOf("a11y", "tree"), listOf("exec", "bash", "-c", "ls"),
            listOf("git", "login"), listOf("gh", "pr", "list"), listOf("python3", "-c", "print(1)"), listOf("node", "-e", "1"),
            listOf("browser", "open", "https://example.com"), listOf("apk-update", "status"), listOf("core_status"),
        )) {
            assertEquals(argv.toString(), CliBroker.NOT_HERE to true, CliBroker.answer(argv, catalogue))
        }
        assertTrue(calls.toString(), calls.isEmpty())
    }

    @Test fun helpAndAnEmptyCommandLineAnswerTheUsageAndAReadNeverGrants() {
        val calls = mutableListOf<List<String>>()
        val catalogue: (List<String>) -> Pair<String, Boolean>? = { calls.add(it); "never" to false }
        assertEquals(CliBroker.USAGE to false, CliBroker.answer(listOf("help"), catalogue))
        assertEquals(CliBroker.USAGE to false, CliBroker.answer(listOf("--help"), catalogue))
        assertEquals(CliBroker.USAGE to false, CliBroker.answer(listOf("-h"), catalogue))
        assertEquals(CliBroker.USAGE to true, CliBroker.answer(emptyList(), catalogue))
        assertTrue(calls.toString(), calls.isEmpty())
        // a catalogue verb the catalogue cannot answer is a failure, never a grant
        assertEquals(CliBroker.USAGE to true, CliBroker.answer(listOf("skill", "read"), { null }))
    }

    @Test fun theReplyIsOneStatusByteThenTheText() {
        val ok = ByteArrayOutputStream().also { CliBroker.writeReply(it, "skill body\n", false) }
        assertEquals("0skill body\n", ok.toString("UTF-8"))
        val failed = ByteArrayOutputStream().also { CliBroker.writeReply(it, "no such skill", true) }
        assertEquals("1no such skill", failed.toString("UTF-8"))
    }

    @Test fun theCliBrokerCannotRunOrReadAnything() {
        val source = File("src/main/java/kr/kivilab/appbot/CliBroker.kt").readText()
        for (runner in listOf("ExecTool", "ProcessBuilder", "ShellTool", "Runtime.getRuntime", "java.io.File", "File(",
            "ProcBroker.", "JudgeBroker.")) assertFalse(runner, runner in source)
    }
    @Test
    fun aSkillVerbThatWritesIsRefusedOnThePhone() {
        val asked = ArrayList<List<String>>()
        for (verb in listOf("edit", "contribute", "add", "delete", "like", "EDIT", "unknown-verb")) {
            val (text, failed) = CliBroker.answer(listOf("skill", verb, "some-skill")) { asked.add(it); "written" to false }
            assertTrue(verb, failed)
            assertEquals(verb, CliBroker.NOT_HERE, text)
        }
        assertTrue(CliBroker.answer(listOf("skill")) { asked.add(it); "written" to false }.second)
        assertEquals(emptyList<List<String>>(), asked)
        for (verb in listOf("read", "show", "search", "find", "list", "ls")) CliBroker.answer(listOf("skill", verb, "x")) { asked.add(it); "ok" to false }
        assertEquals(6, asked.size)
    }

    /** The MCP gate credits a skill read only in McpDispatcher, for the verified caller of that call. This road never goes there. */
    @Test
    fun aSkillReadOverThisRoadCreditsNoCaller() {
        val source = listOf("src/main/java/kr/kivilab/appbot/CliBroker.kt", "app/src/main/java/kr/kivilab/appbot/CliBroker.kt")
            .map { java.io.File(it) }.first { it.isFile }.readText()
        for (name in listOf("recordRead", "recordSearch", "McpDispatcher", "McpServer", "McpGateStage", "McpSessionRecorder")) {
            assertTrue(name, name !in source)
        }
    }

}
