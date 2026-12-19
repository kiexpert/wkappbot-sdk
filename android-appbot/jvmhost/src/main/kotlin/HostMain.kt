package kr.kivilab.appbot.jvmhost

import kr.kivilab.appbot.ClientRegistry
import kr.kivilab.appbot.HarnessVerdict
import kr.kivilab.appbot.McpGateStage
import kr.kivilab.appbot.McpSessionIds
import kr.kivilab.appbot.McpSessionRecorder
import kr.kivilab.appbot.SessionLog
import kr.kivilab.appbot.SessionTools
import kr.kivilab.appbot.TokenStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * HTTP 127.0.0.1 /mcp in front of the phone's real server-side code: ClientRegistry (named tokens, live sessions, the locks), McpSessionIds,
 * McpGateStage, McpSessionRecorder + SessionLog (the redacted JSONL transcripts) and SessionTools (session_list/read/export). Android-only verbs
 * answer from a fixture tree. The harness judge is "allow" here (its rules live in the signed JS core, not in this host).
 * Usage: HostMainKt <port> (token from env HOST_TOKEN, session files under env HOST_SESSIONS_DIR); prints "READY <port>".
 */
private const val VERBS_READ = "a11y_tree,a11y_find,a11y_snapshot,a11y_windows,core_status,ai_list"
private val FIXTURE_TREE = "Settings\n  [button] Wi-Fi (ref=n1)\n  [button] Bluetooth (ref=n2)\n  [switch] Airplane mode (ref=n3)"

private class MemStore : TokenStore {
    @Volatile private var json: String? = null
    override fun read(): String? = json
    override fun legacyToken(): String? = null
    override fun write(json: String): Boolean { this.json = json; return true }
}

private fun tools(): JSONArray {
    val names = VERBS_READ.split(',') + listOf("a11y_click", "a11y_type", "app_launch", "speak", "intent", "wkappbot_cli") + SessionTools.NAMES
    return JSONArray().also { arr -> names.forEach { arr.put(JSONObject().put("name", it).put("description", "fixture $it").put("inputSchema", JSONObject().put("type", "object"))) } }
}

private class Host(mainToken: String, private val sessionsRoot: File) {
    val registry = ClientRegistry(MemStore()).also { it.addWithToken(mainToken, "기본") }
    val sessions = McpSessionIds()
    private val log = SessionLog(sessionsRoot, "jvmhost")
    private val recorder = McpSessionRecorder(registry, { log }, { _, _, _, _ -> HarnessVerdict("allow") }, { it in SessionTools.NAMES })

    fun handle(raw: String, token: String, sessionHeader: String?, owner: String): Pair<JSONObject?, String?> {
        val req = runCatching { JSONObject(raw) }.getOrElse { return JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL)
            .put("error", JSONObject().put("code", -32700).put("message", "parse error")) to null }
        val minted = if (req.optString("method") == "initialize") sessions.open(owner) else null
        val sid = minted ?: sessionHeader
        val rec = recorder.begin(req, token, null, null, sid)
        rec?.request()
        val id = req.opt("id") ?: return null to minted
        fun ok(r: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r)
        val reply: JSONObject = if (rec?.verdict?.blocks == true) ok(McpGateStage.textResult(rec.verdict.text.ifEmpty { "blocked by harness" }, true))
        else when (val method = req.optString("method")) {
            "initialize" -> {
                registry.recordActivity(token, req.optJSONObject("params")?.optJSONObject("clientInfo"))
                ok(JSONObject().put("protocolVersion", "2025-11-25").put("serverInfo", JSONObject().put("name", "appbot-jvmhost").put("version", "fixture"))
                    .put("capabilities", JSONObject().put("tools", JSONObject())))
            }
            "ping" -> ok(JSONObject())
            "tools/list" -> { registry.recordActivity(token); ok(JSONObject().put("tools", tools())) }
            "tools/call" -> {
                registry.recordActivity(token); registry.recordToolCall(token)
                val params = req.optJSONObject("params") ?: JSONObject()
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                when (val g = McpGateStage.before(registry.gate, sid, name, args, bypassed = false, debuggable = true) { registry.recordRefusal(token) }) {
                    is McpGateStage.Outcome.Answer -> ok(g.result)
                    McpGateStage.Outcome.Proceed -> {
                        val r = SessionTools.call(sessionsRoot, name, args, SessionLog.ownerKey(token))?.let { McpGateStage.textResult(it.toString(), !it.optBoolean("ok")) }
                            ?: when (name) {
                                "a11y_tree", "a11y_snapshot", "a11y_find", "a11y_windows" -> McpGateStage.textResult(FIXTURE_TREE, false)
                                "core_status" -> McpGateStage.textResult("{\"ok\":true,\"fixture\":true}", false)
                                "ai_list" -> McpGateStage.textResult("{\"ok\":true,\"peers\":[]}", false)
                                "wkappbot_cli" -> McpGateStage.textResult("{\"ok\":true,\"fixture\":true}", false)
                                else -> McpGateStage.textResult("fixture: $name ran (no device)", false)
                            }
                        McpGateStage.appendBriefing(registry.gate, sid, r)
                        ok(r)
                    }
                }
            }
            else -> JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", -32601).put("message", "method not found: $method"))
        }
        rec?.reply(reply)
        return reply to minted
    }

    private fun health(): String = JSONObject().put("ok", true).put("host", "jvmhost").put("tokenCount", registry.list().size)
        .put("sessions", registry.sessionsJson()).toString()

    fun serve(c: Socket) { c.use {
        val inp = it.getInputStream()
        fun line(): String? {
            val b = ByteArrayOutputStream()
            while (true) { val x = inp.read(); if (x < 0) return if (b.size() == 0) null else b.toString(Charsets.UTF_8); if (x == '\n'.code) break; if (x != '\r'.code) b.write(x) }
            return b.toString(Charsets.UTF_8)
        }
        val request = line() ?: return
        val headers = HashMap<String, String>()
        while (true) { val h = line() ?: break; if (h.isEmpty()) break; h.split(':', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> headers[p[0].trim().lowercase()] = p[1].trim() } }
        val body = String(readN(inp, headers["content-length"]?.toIntOrNull() ?: 0), Charsets.UTF_8)
        fun respond(code: Int, text: String, extra: Map<String, String> = emptyMap()) {
            val b = text.toByteArray()
            val head = StringBuilder("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n")
            extra.forEach { (k, v) -> head.append("$k: $v\r\n") }
            it.getOutputStream().write((head.append("\r\n").toString()).toByteArray() + b); it.getOutputStream().flush()
        }
        if (request.startsWith("GET /health ")) return respond(200, health())
        val presented = headers["authorization"]?.removePrefix("Bearer ")?.trim()
        val authorized = presented != null && registry.isValid(presented)
        if (request.startsWith("POST /admin/token ") || request.startsWith("POST /admin/revoke ")) {
            // QA-only token management (the phone does this in its Settings screen), allowed for any valid token
            if (!authorized) return respond(401, "")
            val o = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            return if (request.startsWith("POST /admin/token ")) respond(200, JSONObject().put("token", registry.add(o.optString("name", "proof")).token).toString())
            else { registry.revoke(o.optString("token")); respond(200, "{\"ok\":true}") }
        }
        if (!request.startsWith("POST /mcp ")) return respond(404, "")
        if (!authorized) return respond(401, "", mapOf("WWW-Authenticate" to "Bearer"))
        val token = presented!!
        val owner = SessionLog.ownerKey(token)
        val isInit = runCatching { JSONObject(body).optString("method") == "initialize" }.getOrDefault(false)
        val header = headers["mcp-session-id"]
        if (!isInit && header != null && !sessions.check(owner, header)) return respond(404, McpSessionIds.NOT_FOUND_BODY)
        val (reply, minted) = handle(body, token, if (isInit) null else header, owner)
        if (reply == null) return respond(202, "")
        respond(200, reply.toString(), if (minted != null) mapOf("Mcp-Session-Id" to minted) else emptyMap())
    } }

    private fun readN(inp: InputStream, n: Int): ByteArray { val out = ByteArray(n); var o = 0; while (o < n) { val r = inp.read(out, o, n - o); if (r < 0) break; o += r }; return out }
}

fun main(args: Array<String>) {
    val token = System.getenv("HOST_TOKEN")?.takeIf { it.length >= 16 } ?: error("set HOST_TOKEN (16+ chars)")
    val root = File(System.getenv("HOST_SESSIONS_DIR") ?: java.nio.file.Files.createTempDirectory("jvmhost-sessions").toString()).also { it.mkdirs() }
    val server = ServerSocket(args.firstOrNull()?.toIntOrNull() ?: 0, 50, InetAddress.getByName("127.0.0.1"))
    val host = Host(token, root)
    println("READY ${server.localPort}"); System.out.flush()
    while (true) { val c = server.accept(); thread(isDaemon = true) { runCatching { host.serve(c) } } }
}
