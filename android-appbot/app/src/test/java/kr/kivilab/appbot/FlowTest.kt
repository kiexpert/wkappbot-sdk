package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FlowTest {
    private val dir: File = Files.createTempDirectory("flow").toFile()
    private val seal: (String) -> String? = { "seal:" + it.hashCode() }
    private val book = FlowBook(seal) { dir }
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

    private fun kept(name: String, text: String) {
        File(dir, "$name.flow").writeText(text)
        File(dir, "$name.owner").writeText("me\n" + seal("$name\nme\n$text"))
    }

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
        kept("w", "@timeout 3\napp launch a\napp launch b\n")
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

    @Test fun whatLooksLikeAKeyIsTold() {
        listOf("4111 1111 1111 1111", "482913", "900101-1234567", "sk-Abc123Abc123Abc123Abc123", "Bearer abcdef123456").forEach { assertTrue(it, Redact.keyLike(it)) }
        listOf("plain words", "hello", "4111 1111 1111 1112", "meet at 12 on floor 3", "김철수", "").forEach { assertFalse(it, Redact.keyLike(it)) }
    }

    @Test fun aSendingButtonIsKnownByItsIdAndAShortYesAfterTypingAsks() {
        listOf("btn_send", "sendButton", "payment_submit", "OKSendBtn", "이체하기", "주문", "탈퇴", "확정").forEach { assertTrue(it, FlowFormat.risky(it)) }
        listOf("resend_timer_label", "border", "저장", "btn_save").forEach { assertFalse(it, FlowFormat.risky(it)) }
        val typed = FlowBook.Done(listOf("a11y", "type", "phone:p#message", "hi"))
        fun click(name: String, label: String) = FlowBook.Done(listOf("a11y", "click", "phone:p#$name"), label = label)
        fun asks(vararg calls: FlowBook.Done) = book.flowOf(calls.toList()).steps.last().confirm
        assertTrue(asks(typed, click("확인", "확인")))
        assertTrue(asks(typed, click("button1", "")))
        assertTrue(asks(typed, click("go", "→")))
        assertTrue(asks(click("btn2", "삭제")))
        assertFalse(asks(typed, click("저장", "저장")))
        assertFalse(asks(click("확인", "확인")))
    }

    @Test fun aRunStopsForAnotherAppAndAFailedAnswerDoesNotCarryTheSecret() {
        record()
        flow("save", "login", "--last", "3")
        var front = "p"
        val taken = object : FlowRunner.Host {
            val ran = mutableListOf<List<String>>()
            override fun run(words: List<String>) = """{"ok":true}""".to(false).also { ran.add(words) }
            override fun locked() = false
            override fun front() = front
            override fun awaitTarget(words: List<String>, timeoutMs: Long): String? =
                if (ran.size < 2) null else "waiting".also { front = "settings" }
        }
        val stopped = runner.command(listOf("flow", "run", "login", "password=x"), "me", "s", { taken })
        assertTrue(stopped.getString("error"), "came to the front" in stopped.getString("error"))
        assertEquals(2, taken.ran.size)
        val echo = object : FlowRunner.Host {
            override fun run(words: List<String>) = "could not type ${words.last()}" to true
            override fun locked() = false
            override fun awaitTarget(words: List<String>, timeoutMs: Long): String? = null
        }
        val failed = runner.command(listOf("flow", "run", "login", "--from", "2", "password=s3cr3t-value"), "me", "s", { echo })
        assertFalse(failed.toString(), "s3cr3t-value" in failed.toString())
    }

    @Test fun aDesktopFlowRunsAndAFlagAfterASecretIsNotTakenForIt() {
        kept("web", "cdp navigate https://example.com\ncdp type #q hi\n")
        val web = Screen()
        assertTrue(flow("run", "web", screen = web).getBoolean("ok"))
        assertEquals(listOf("browser", "open", "https://example.com"), web.ran[0])
        assertEquals("browser", web.ran[1][0])
        assertEquals("a11y_type", PhoneSteps.call(listOf("a11y", "type", "phone:p#f", "x", "--no-enter"))!!.first)
        val secret = FlowBook.Done(listOf("a11y", "type", "phone:p#f", "hunter2", "--launch"), secret = true)
        val text = FlowFormat.write(book.flowOf(listOf(secret)))
        assertFalse(text, "hunter2" in text)
        assertTrue(text, "--launch" in text)
        assertThrows(IllegalArgumentException::class.java) { FlowFormat.parse("app launch a\n@confirm\n") }
    }

    /** The same files the desktop reader's test reads; `expect-gone` is desktop-only and the phone says so. */
    @Test fun theSharedSampleFilesReadAsTheDesktopReadsThem() {
        val folder = File(javaClass.getResource("/flow-samples/basic.flow")!!.toURI()).parentFile
        val samples = folder.listFiles { f -> f.name.endsWith(".flow") }!!
        assertEquals(11, samples.size)
        for (sample in samples) {
            val name = sample.name.removeSuffix(".flow")
            val expected = JSONObject(File(folder, "$name.json").readText())
            if (expected.optBoolean("error") || name == "expect-gone") {
                assertThrows(name, IllegalArgumentException::class.java) { FlowFormat.parse(sample.readText()) }
                continue
            }
            val read = FlowFormat.parse(sample.readText())
            val blanks = expected.getJSONArray("blanks")
            assertEquals(name, List(blanks.length()) { blanks.getJSONObject(it).let { b -> FlowFormat.Blank(b.getString("name"), b.getBoolean("secret")) } }, read.blanks)
            val steps = expected.getJSONArray("steps")
            assertEquals(name, List(steps.length()) { i ->
                val step = steps.getJSONObject(i)
                val words = step.getJSONArray("words")
                FlowFormat.Step(List(words.length()) { words.getString(it) }, if (step.isNull("timeout")) null else step.getInt("timeout"), step.getBoolean("confirm"))
            }, read.steps)
        }
    }

    @Test fun aRewrittenFileDoesNotRunAndOnlyFlowStepsDo() {
        val sealed = FlowBook(seal) { dir }
        val runs = FlowRunner(sealed)
        fun run(vararg args: String, screen: Screen = Screen()) = runs.command(listOf("flow") + args, "me", "s", { screen })
        sealed.add("s", FlowBook.Done(listOf("app", "launch", "p")))
        assertTrue(run("save", "f", "--last", "1").getBoolean("ok"))
        assertTrue(run("run", "f").getBoolean("ok"))
        File(dir, "f.flow").appendText("sh rm x y\n")
        assertTrue("changed outside" in run("run", "f").getString("error"))
        kept("h", "app launch p\nsh rm x\n")
        val screen = Screen()
        assertTrue("not a step" in flow("run", "h", screen = screen).getString("error"))
        assertTrue(screen.ran.isEmpty())
        assertTrue("no blank" in flow("run", "h", "nope=1", screen = screen).getString("error"))
    }

    @Test fun aButtonThatNowReadsPayAsks() {
        kept("n", "a11y click phone:p#btn_primary\n")
        val screen = object : FlowRunner.Host {
            var pressed = 0
            override fun run(words: List<String>) = """{"ok":true}""".to(false).also { pressed++ }
            override fun locked() = false
            override fun awaitTarget(words: List<String>, timeoutMs: Long): String? = null
            override fun label(words: List<String>) = "결제하기"
        }
        val stopped = runner.command(listOf("flow", "run", "n"), "me", "s", { screen })
        assertTrue(stopped.toString(), "needs a yes" in stopped.getString("error"))
        assertEquals(0, screen.pressed)
        assertTrue(runner.command(listOf("flow", "run", "n", "--confirm", "1"), "me", "s", { screen }).getBoolean("ok"))
        assertTrue(FlowFormat.secretName("et_card_cvc") && FlowFormat.secretName("loginPin") && !FlowFormat.secretName("spinner"))
    }

    @Test fun withoutAKeyNoFlowIsKeptAndNoneRuns() {
        val keyless = FlowRunner(FlowBook({ null }) { dir })
        val book = FlowBook({ null }) { dir }
        assertThrows(IllegalArgumentException::class.java) { book.save("k", "me", FlowFormat.parse("app launch p\n")) }
        File(dir, "u.flow").writeText("app launch p\n")
        File(dir, "u.owner").writeText("me\nunsealed")
        val screen = Screen()
        assertFalse(keyless.command(listOf("flow", "run", "u"), "me", "s", { screen }).getBoolean("ok"))
        assertTrue(screen.ran.isEmpty())
    }

    @Test fun hidingASecretFromTheLogKeepsTheAnswerWhole() {
        val answer = JSONObject("""{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"typed text true 2000"}],"isError":false,"size":2000}}""")
        val logged = FlowDispatch.Logged(JSONObject(), listOf("text", "true", "2000")).reply(answer)!!
        val result = logged.getJSONObject("result")
        assertEquals(2000, result.getInt("size"))
        assertFalse(result.getBoolean("isError"))
        assertEquals("text", result.getJSONArray("content").getJSONObject(0).getString("type"))
        assertEquals("typed *** *** ***", result.getJSONArray("content").getJSONObject(0).getString("text"))
        // what was in the field before is in a typing call's screen changes
        val typed = JSONObject("""{"id":2,"result":{"content":[{"type":"text","text":"removed 4111 1111 1111 1111"}],"isError":false}}""")
        assertFalse("4111" in FlowDispatch.Logged(JSONObject(), listOf("482913"), typing = true).reply(typed).toString())
    }

    /** A plain type into the field answers with the line it replaced, which may be a card number. */
    @Test fun noTypingCallKeepsItsAnswerInTheLog() {
        val backend = object : McpBackend {
            override val debuggable = true
            override fun gateBypassed() = false
            override fun serverVersion() = "t"
            override fun toolList() = org.json.JSONArray()
            override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) = JSONObject()
            override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
            override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
            override fun coreBudget(request: String): String? = null
            override fun filesDir(): File = dir
        }
        val flows = FlowDispatch(backend)
        val answer = JSONObject("""{"id":3,"result":{"content":[{"type":"text","text":"removed 5500 0000 0000 0004"}],"isError":false}}""")
        listOf("""{"name":"a11y_type","arguments":{"text":"plain again"}}""", """{"name":"a11y_type","arguments":{"text":""}}""",
            """{"name":"wkappbot_cli","arguments":{"args":["a11y","type","phone:p#f","plain"]}}""").forEach { params ->
            val request = JSONObject().put("method", "tools/call").put("params", JSONObject(params))
            val logged = flows.forLog(request)
            assertEquals(params, request.toString(), logged.request.toString())
            assertFalse(params, "5500" in logged.reply(answer).toString())
        }
    }
}
