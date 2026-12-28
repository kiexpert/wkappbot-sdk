package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Every road that records typed or shown text, run with a made-up six-digit code: it must reach no session file. */
class TypedSecretRoadsTest {
    private val code = "736204"
    private val dir: File = Files.createTempDirectory("roads").toFile()
    private val backend = object : McpBackend {
        override val debuggable = true
        override fun gateBypassed() = false
        override fun serverVersion() = "t"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) = JSONObject()
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir(): File = dir
    }
    private var ids = 0
    private val log = SessionLog(dir, "t", clock = { 0L }, newUuid = { "u${ids++}" })
    private val recorder = McpSessionRecorder(ClientRegistry(object : TokenStore {
        override fun read(): String? = null
        override fun legacyToken(): String? = null
        override fun write(json: String) = true
    }), { log }, { _, _, _, _ -> HarnessVerdict("allow") }, { false })
    private val flows = FlowDispatch(backend)
    private val judged = StringBuilder()

    /** One call as the dispatcher records it; [shown] is what the tool answered. */
    private fun call(name: String, args: JSONObject, shown: String = """{"ok":true,"added":["$code"]}""") {
        val request = JSONObject().put("jsonrpc", "2.0").put("id", ids).put("method", "tools/call")
            .put("params", JSONObject().put("name", name).put("arguments", args))
        val logged = flows.forLog(request)
        judged.append(logged.record)
        recorder.hide(logged.secrets)
        val rec = recorder.begin(logged.request, "token", null, null, null, logged.record)!!
        rec.request()
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", shown))))
        rec.reply(logged.reply(reply))
    }

    private fun written() = dir.walkTopDown().filter { it.name.endsWith(".jsonl") }.joinToString("") { it.readText() }

    private fun hidden(name: String, args: JSONObject) {
        call(name, args)
        assertTrue(written().isNotEmpty())
        // ids and hashes are the only other digits: the code as a run of its own is what counts
        val found = Regex("(?<![0-9a-f])$code(?![0-9a-f])")
        assertFalse(written(), found.containsMatchIn(written()))
        assertFalse(judged.toString(), found.containsMatchIn(judged))
    }

    private fun cli(vararg words: Any) = hidden("wkappbot_cli", JSONObject().put("args", JSONArray(words.toList())))
    private fun cli(line: String) = hidden("wkappbot_cli", JSONObject().put("args", line))

    @Test fun a11yType() = hidden("a11y_type", JSONObject().put("target", "f").put("text", code))
    @Test fun browserType() = hidden("browser_type", JSONObject().put("selector", "#q").put("text", code))
    @Test fun imeType() = hidden("ime_type", JSONObject().put("text", code))
    @Test fun cliPhoneTarget() = cli("a11y", "type", "phone:p#f", code)
    @Test fun cliTextAlone() = cli("a11y", "type", code)
    @Test fun cliTextThenTarget() = cli("a11y", "type", code, "field")
    @Test fun cliExactNodeWrite() = cli("a11y", "type", code, "field", "p.q", "3")
    @Test fun cliUpperCase() = cli("A11Y", "TYPE", code)
    @Test fun cliNumberInTheArray() = cli("a11y", "type", "phone:p#f", 736204)
    @Test fun cliOneString() = cli("a11y type phone:p#f $code")
    @Test fun cliImeType() = cli("ime", "type", code)
    @Test fun cliBrowserType() = cli("browser", "type", "#q", code)
    @Test fun cliCdpType() = cli("cdp", "type", "#q", code)
    @Test fun flowRunValue() = cli("flow", "run", "card", "number=$code")

    @Test fun cliUpperCaseWithAPhoneTarget() = cli("A11Y", "TYPE", "phone:p#f", code)
    @Test fun cliFlagBeforeThePhoneTarget() = cli("a11y", "type", "--launch", "phone:p#f", code)

    @Test fun shellInputText() = cli("sh", "input text $code")
    @Test fun shellInputTextAsWords() = cli("sh", "input", "keyboard", "text", code)
    @Test fun shellOneString() = cli("sh input text $code")
    @Test fun execBashInputText() = cli("exec", "bash", "-c", "input -d 0 text '$code' && echo done")
    @Test fun shellTypingThroughTheCli() = cli("sh", "wkappbot a11y type $code")

    /** Hiding the typed word from the record hides nothing from the judge: the rest of a command still has to be judged. */
    @Test fun theJudgeSeesTheWholeShellCommand() {
        val request = JSONObject("""{"method":"tools/call","params":{"name":"wkappbot_cli","arguments":{"args":["sh","input text $code; rm -r x"]}}}""")
        val logged = flows.forLog(request)
        assertTrue("$code; rm -r x" in logged.request.toString())
        val record = logged.record.toString()
        assertFalse(record, code in record)
        assertTrue(record, "rm -r x" in record)
    }

    /** The record is the audit trail too: typed words go, another command beside or inside them stays. */
    private fun recorded(command: String) = FlowSteps.hideInCommand(command)

    @Test fun aSubstitutionStaysReadable() {
        assertEquals("input text $(rm -r x)", recorded("input text $(rm -r x)").first)
        assertEquals("input text `rm -r x` ***", recorded("input text `rm -r x` $code").first)
        assertEquals(listOf(code), recorded("input text $(rm -r x; ls) $code").second)
        assertEquals("input text $(input text ***)", recorded("input text $(input text $code)").first)
    }

    @Test fun whatFollowsInsideAnEnclosingQuoteStaysReadable() {
        assertEquals("""exec bash -c "input text *** && rm -r x"""", recorded("""exec bash -c "input text $code && rm -r x"""").first)
        assertEquals("""bash -c 'input text ***'; rm -r x""", recorded("""bash -c 'input text $code'; rm -r x""").first)
        assertEquals("input text ***", recorded("""input text "a; $code"""").first)
    }

    /** The field still shows the code: a later read, or a background task's stored answer, records none of it. */
    @Test fun aLaterReadOfTheScreen() {
        call("a11y_type", JSONObject().put("text", code))
        hidden("a11y_tree", JSONObject())
        call("task_status", JSONObject().put("task_id", "1"), """{"result":"removed $code"}""")
        assertFalse(written(), "removed $code" in written())
        assertTrue("removed ***" in written())
    }

    @Test fun theOwnersClearRemovesEveryRecord() {
        call("a11y_type", JSONObject().put("text", "plain words"))
        assertEquals(1, log.recordCount())
        assertEquals(1, log.clearRecords())
        assertEquals(0, log.recordCount())
        assertEquals("", written())
        call("a11y_tree", JSONObject(), "after")
        assertTrue("after" in written())
    }

    @Test fun whatIsNotASecretStaysReadable() {
        call("a11y_type", JSONObject().put("text", "plain words"))
        call("a11y_tree", JSONObject(), "plain words")
        assertTrue("plain words" in written())
    }
}
