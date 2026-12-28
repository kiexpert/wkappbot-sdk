package kr.kivilab.appbot

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files

/** `media_pcm_probe` is off by default, and no road that records a call keeps its path. Names and numbers here are made up. */
class PcmProbeRecordTest {
    private val path = "/sdcard/Fake/Zzfakeperson_010-0000-0000.m4a"
    private val private = listOf("Zzfakeperson", "010-0000-0000", "/sdcard/Fake")
    private val dir: File = Files.createTempDirectory("pcmrec").toFile()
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
    private var verdict = HarnessVerdict("allow")
    private val judged = StringBuilder()
    private val recorder = McpSessionRecorder(ClientRegistry(object : TokenStore {
        override fun read(): String? = null
        override fun legacyToken(): String? = null
        override fun write(json: String) = true
    }), { log }, { _, args, _, _ -> judged.append(args.toString().replace("\\/", "/")); verdict }, { false })
    private val flows = FlowDispatch(backend)

    /** One call, recorded the way the dispatcher records it. */
    private fun call(name: String, args: JSONObject, shown: String) {
        val request = JSONObject().put("jsonrpc", "2.0").put("id", ids).put("method", "tools/call")
            .put("params", JSONObject().put("name", name).put("arguments", args))
        val logged = flows.forLog(request)
        recorder.hide(logged.secrets)
        val rec = recorder.begin(logged.request, "token", null, null, null, logged.record)!!
        rec.request()
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", shown))))
        rec.reply(logged.reply(reply))
    }

    private fun written() = dir.walkTopDown().filter { it.name.endsWith(".jsonl") }.joinToString("") { it.readText() }.replace("\\/", "/")

    private fun assertNotRecorded() {
        val text = written()
        assertTrue(text, text.contains(PcmProbePolicy.PATH_NOT_RECORDED))
        private.forEach { assertFalse(text, text.contains(it)) }
        assertTrue("the judge must see the real arguments", judged.contains(path))
    }

    private fun probe(shown: String) {
        call(PcmProbePolicy.TOOL, JSONObject().put("path", path).put("maxSeconds", 5).put("text", path).put(path, 1), shown)
        assertNotRecorded()
    }

    @Test fun featureOff() = probe("""{"ok":false,"error":"owner_opt_in_off"}""")
    @Test fun featureOn() = probe("""{"ok":true,"mode":"aggregate","aggregate":{"samples":16000}}""")

    @Test fun refusedByTheHarnessWithThePathInItsText() {
        verdict = HarnessVerdict("block", "blocked: $path")
        probe("blocked: $path")
    }

    @Test fun commandForms() {
        for (args in listOf(JSONArray(listOf("media_pcm_probe", path)), "media_pcm_probe $path", "sh media_pcm_probe $path")) {
            call("wkappbot_cli", JSONObject().put("args", args), "unsupported command: media_pcm_probe $path")
        }
        assertNotRecorded()
    }

    @Test fun offByDefault() {
        // preferences that hold nothing answer with the default the caller passes
        val empty = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            if (method.name == "getBoolean") args!![1] else null
        } as SharedPreferences
        assertFalse(MediaCodecPcmProbe.ownerEnabled(empty))
    }
}
