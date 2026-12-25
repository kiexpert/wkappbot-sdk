package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FlowTest {
    private val dir: File = Files.createTempDirectory("flow").toFile()
    private val book = FlowBook { dir }
    private val runner = FlowRunner(book)

    private class Screen : FlowRunner.Host {
        val ran = mutableListOf<List<String>>()
        var lockedAfter = Int.MAX_VALUE
        var missing: String? = null
        override fun run(words: List<String>) = """{"ok":true,"changed":true}""".to(false).also { ran.add(words) }
        override fun locked() = ran.size >= lockedAfter
        override fun awaitTarget(words: List<String>, timeoutMs: Long) = if (words.getOrNull(2) == missing) "something else" else null
    }

    private fun flow(vararg args: String, owner: String = "me", screen: Screen = Screen()) =
        runner.command(listOf("flow") + args, owner, "s", { screen })

    private fun record() {
        book.add("s", FlowBook.Done(listOf("a11y", "type", "phone:p#flow name", "김 \${x} \"q\"")))
        book.add("s", FlowBook.Done(listOf("a11y", "type", "phone:p#flow secret", "hunter2"), secret = true))
        book.add("s", FlowBook.Done(listOf("a11y", "click", "phone:p#저장")))
    }

    @Test fun aSecretIsNeverWrittenAndEverythingElseComesBackAsTyped() {
        record()
        assertTrue(flow("save", "login", "--last", "3").getBoolean("ok"))
        val text = File(dir, "login.flow").readText()
        assertFalse("hunter2" in text)
        assertTrue("@blank password secret" in text)
        val screen = Screen()
        assertTrue(flow("run", "login", "password=pw 1", screen = screen).getBoolean("ok"))
        assertEquals("김 \${x} \"q\"", screen.ran[0][3])
        assertEquals("pw 1", screen.ran[1][3])
    }

    @Test fun nothingRunsWithoutItsBlankAndARunStopsAtTheStepThatDoesNotFit() {
        record()
        flow("save", "login", "--last", "3")
        val none = Screen()
        assertTrue("password" in flow("run", "login", screen = none).getString("error"))
        assertTrue(none.ran.isEmpty())
        val gone = Screen().apply { missing = "phone:p#저장" }
        val stopped = flow("run", "login", "password=x", screen = gone)
        assertEquals(3, stopped.getInt("step"))
        assertEquals(2, gone.ran.size)
        val locked = Screen().apply { lockedAfter = 1 }
        assertEquals(2, flow("run", "login", "password=x", screen = locked).getInt("step"))
        assertTrue(flow("run", "login", "--from", "3", screen = Screen()).getBoolean("ok"))
    }

    @Test fun anotherClientIsRefusedAndARiskyStepNeedsAYes() {
        book.add("s", FlowBook.Done(listOf("a11y", "click", "phone:p#삭제")))
        flow("save", "wipe", "--last", "1")
        assertTrue("consent" in flow("run", "wipe", owner = "other").getString("error"))
        val screen = Screen()
        assertTrue("--confirm" in flow("run", "wipe", screen = screen).getString("error"))
        assertTrue(screen.ran.isEmpty())
        assertTrue(flow("run", "wipe", "--confirm", "all", screen = screen).getBoolean("ok"))
    }

    @Test fun theRunSetsHowLongAStepWaitsUnlessTheStepSaysItself() {
        val waited = mutableListOf<Long>()
        val screen = object : FlowRunner.Host {
            override fun run(words: List<String>) = """{"ok":true}""" to false
            override fun locked() = false
            override fun awaitTarget(words: List<String>, timeoutMs: Long): String? = null.also { waited.add(timeoutMs) }
        }
        File(dir, "w.flow").writeText("@timeout 3\napp launch a\napp launch b\n")
        File(dir, "w.owner").writeText("me")
        assertTrue(runner.command(listOf("flow", "run", "w", "--wait", "7"), "me", "s", { screen }).getBoolean("ok"))
        assertEquals(listOf(3000L, 7000L), waited)
    }

    @Test fun aValueStaysOneArgument() {
        val step = FlowFormat.Step(listOf("a11y", "type", "phone:p#\${field}", "\${text}"))
        assertThrows(IllegalArgumentException::class.java) { FlowFormat.fill(step, mapOf("field" to "a#b", "text" to "x")) }
        assertThrows(IllegalArgumentException::class.java) { FlowFormat.fill(step, mapOf("field" to "a", "text" to "--from")) }
        assertThrows(IllegalArgumentException::class.java) { FlowFormat.fill(step, mapOf("field" to "a", "text" to "x\ny")) }
        assertEquals(listOf("a", "b c", "d\"e", ""), FlowFormat.split("a 'b c' \"d\\\"e\" \"\""))
    }
}
