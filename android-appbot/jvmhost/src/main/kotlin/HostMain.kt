package kr.kivilab.appbot.jvmhost

import kr.kivilab.appbot.McpActionGate
import kr.kivilab.appbot.McpGateStage
import kr.kivilab.appbot.McpSessionIds
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * HTTP 127.0.0.1 /mcp in front of the phone's real gate code. Same wire rules as the app's McpServer for what the lock proofs touch:
 * bearer auth (401), a server-minted Mcp-Session-Id at initialize bound to the caller's owner key, 404 for an unknown id, then McpGateStage for every
 * tools/call. Android-only verbs answer from a fixture tree. Usage: HostMainKt <port> (token from env HOST_TOKEN); prints "READY <port>".
 */
private const val VERBS_READ = "a11y_tree,a11y_find,a11y_snapshot,a11y_windows,core_status,ai_list"
private val FIXTURE_TREE = "Settings\n  [button] Wi-Fi (ref=n1)\n  [button] Bluetooth (ref=n2)\n  [switch] Airplane mode (ref=n3)"

private fun ownerKey(token: String): String =
    MessageDigest.getInstance("SHA-256").digest("appbot-owner|$token".toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

private fun tools(): JSONArray {
    val names = (VERBS_READ.split(',') + listOf("a11y_click", "a11y_type", "app_launch", "speak", "intent", "wkappbot_cli"))
    return JSONArray().also { arr -> names.forEach { arr.put(JSONObject().put("name", it).put("description", "fixture $it").put("inputSchema", JSONObject().put("type", "object"))) } }
}

private class Host(private val token: String) {
    val gate = McpActionGate()
    val sessions = McpSessionIds()

    fun handle(raw: String, sessionHeader: String?, owner: String): Pair<JSONObject?, String?> {
        val req = runCatching { JSONObject(raw) }.getOrElse { return JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL)
            .put("error", JSONObject().put("code", -32700).put("message", "parse error")) to null }
        val id = req.opt("id") ?: return null to null
        val method = req.optString("method")
        fun ok(r: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r)
        return when (method) {
            "initialize" -> {
                val minted = sessions.open(owner)
                ok(JSONObject().put("protocolVersion", "2025-11-25").put("serverInfo", JSONObject().put("name", "appbot-jvmhost").put("version", "fixture"))
                    .put("capabilities", JSONObject().put("tools", JSONObject()))) to minted
            }
            "ping" -> ok(JSONObject()) to null
            "tools/list" -> ok(JSONObject().put("tools", tools())) to null
            "tools/call" -> {
                val params = req.optJSONObject("params") ?: JSONObject()
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                val verified = sessionHeader // already checked against the owner by the caller
                when (val g = McpGateStage.before(gate, verified, name, args, bypassed = false, debuggable = true)) {
                    is McpGateStage.Outcome.Answer -> ok(g.result) to null
                    McpGateStage.Outcome.Proceed -> {
                        val r = when (name) {
                            "a11y_tree", "a11y_snapshot", "a11y_find", "a11y_windows" -> McpGateStage.textResult(FIXTURE_TREE, false)
                            "core_status" -> McpGateStage.textResult("{\"ok\":true,\"fixture\":true}", false)
                            "ai_list" -> McpGateStage.textResult("{\"ok\":true,\"peers\":[]}", false)
                            "wkappbot_cli" -> McpGateStage.textResult("{\"ok\":true,\"fixture\":true}", false)
                            else -> McpGateStage.textResult("fixture: $name ran (no device)", false)
                        }
                        McpGateStage.appendBriefing(gate, verified, r)
                        ok(r) to null
                    }
                }
            }
            else -> JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", -32601).put("message", "method not found: $method")) to null
        }
    }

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
        if (!request.startsWith("POST /mcp ")) return respond(404, "")
        if (headers["authorization"] != "Bearer $token") return respond(401, "", mapOf("WWW-Authenticate" to "Bearer"))
        val owner = ownerKey(token)
        val isInit = runCatching { JSONObject(body).optString("method") == "initialize" }.getOrDefault(false)
        val presented = headers["mcp-session-id"]
        if (!isInit && presented != null && !sessions.check(owner, presented)) return respond(404, McpSessionIds.NOT_FOUND_BODY)
        val (reply, minted) = handle(body, if (isInit) null else presented, owner)
        if (reply == null) return respond(202, "")
        respond(200, reply.toString(), if (minted != null) mapOf("Mcp-Session-Id" to minted) else emptyMap())
    } }

    private fun readN(inp: InputStream, n: Int): ByteArray { val out = ByteArray(n); var o = 0; while (o < n) { val r = inp.read(out, o, n - o); if (r < 0) break; o += r }; return out }
}

fun main(args: Array<String>) {
    val token = System.getenv("HOST_TOKEN")?.takeIf { it.length >= 16 } ?: error("set HOST_TOKEN (16+ chars)")
    val server = ServerSocket(args.firstOrNull()?.toIntOrNull() ?: 0, 50, InetAddress.getByName("127.0.0.1"))
    val host = Host(token)
    println("READY ${server.localPort}"); System.out.flush()
    while (true) { val c = server.accept(); thread(isDaemon = true) { runCatching { host.serve(c) } } }
}
