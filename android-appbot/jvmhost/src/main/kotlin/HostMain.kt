package kr.kivilab.appbot.jvmhost

import kr.kivilab.appbot.ClientRegistry
import kr.kivilab.appbot.GateReceipts
import kr.kivilab.appbot.RequiredSkills
import kr.kivilab.appbot.HarnessVerdict
import kr.kivilab.appbot.CallerScope
import kr.kivilab.appbot.McpActionGate
import kr.kivilab.appbot.McpBackend
import kr.kivilab.appbot.McpDispatcher
import kr.kivilab.appbot.McpGateStage
import kr.kivilab.appbot.McpSessionIds
import kr.kivilab.appbot.McpSessionRecorder
import kr.kivilab.appbot.AiNotificationCore
import kr.kivilab.appbot.AiPairing
import kr.kivilab.appbot.LocalAiTools
import kr.kivilab.appbot.PairingResolver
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
 * HTTP 127.0.0.1 /mcp in front of the phone's real dispatch: the SAME McpDispatcher the phone's McpServer runs, with ClientRegistry (named tokens, live
 * sessions, the locks), McpSessionIds, McpSessionRecorder + SessionLog, SessionTools, AiNotificationCore (the AI mailbox tools and the inbox), background
 * tasks, agent dispatch and LocalAiTools. Only [HostBackend] differs from the phone: the Android verbs answer from a fixture tree, code_wait reports that
 * Notification access is not available, and the harness judge is allow-only (its rules live in the signed JS core).
 * Usage: HostMainKt <port> (token from env HOST_TOKEN, session files under env HOST_SESSIONS_DIR); prints "READY <port>".
 */
private const val VERBS_READ = "a11y_tree,a11y_find,a11y_snapshot,a11y_windows,core_status,apk_update_check"
private val FIXTURE_TREE = "Settings\n  [button] Wi-Fi (ref=n1)\n  [button] Bluetooth (ref=n2)\n  [switch] Airplane mode (ref=n3)"

private class MemStore : TokenStore {
    @Volatile private var json: String? = null
    override fun read(): String? = json
    override fun legacyToken(): String? = null
    override fun write(json: String): Boolean { this.json = json; return true }
}

@Suppress("OVERRIDE_DEPRECATION")
private class HostBackend(private val sessionsRoot: File, private val briefs: File, private val notify: () -> AiNotificationCore) : McpBackend {
    override val debuggable = true
    override fun gateBypassed() = false
    override fun serverVersion() = "jvmhost"
    override fun toolList(): JSONArray {
        val names = VERBS_READ.split(',') + listOf("a11y_click", "a11y_type", "app_launch", "speak", "intent", "wkappbot_cli", "a11y_wait", "task_status", "task_cancel", "code_wait") + SessionTools.NAMES
        val arr = JSONArray().also { a -> names.forEach { a.put(JSONObject().put("name", it).put("description", "fixture $it").put("inputSchema", JSONObject().put("type", "object"))) } }
        return notify().addTools(arr)
    }
    override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?): JSONObject {
        SessionTools.call(sessionsRoot, name, args, CallerScope.current())?.let { return McpGateStage.textResult(it.toString(), !it.optBoolean("ok")) }
        return when (name) {
            "a11y_tree", "a11y_snapshot", "a11y_find", "a11y_windows" -> McpGateStage.textResult(FIXTURE_TREE, false)
            "core_status" -> McpGateStage.textResult("{\"ok\":true,\"fixture\":true}", false)
            "wkappbot_cli" -> if (args.optJSONArray("args")?.optString(0) == "agent-cli-fixture")
                // a model CLI asking for a login (the one-time code and address on this line must never reach a notice or a transcript)
                McpGateStage.textResult("AGENT-CLI status=needs-login run='codex login --device-auth' url=https://example.test/device code=ABCD-1234", false)
            else McpGateStage.textResult("{\"ok\":true,\"fixture\":true}", false)
            "a11y_wait", "apk_update_check" -> {
                // a long-running fixture verb: sleeps in small steps so a task_cancel (interrupt) stops it at once
                val until = System.currentTimeMillis() + args.optLong("timeoutMs", 0).coerceIn(0, 20_000)
                while (System.currentTimeMillis() < until) Thread.sleep(25)
                McpGateStage.textResult("{\"ok\":true,\"waited\":true}", false)
            }
            else -> McpGateStage.textResult("fixture: $name ran (no device)", false)
        }
    }
    override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
    override fun codeWait(owner: String, service: String, timeoutMs: Long): JSONObject =
        JSONObject().put("ok", false).put("error", "notification_access_required").put("remedy", "the JVM host has no Notification access")
    override fun coreBudget(request: String): String? = null
    override fun filesDir(): File = briefs
}

private class Host(mainToken: String, sessionsRoot: File, briefs: File) {
    /** Wired as the phone's ClientSessions is: a revoked token leaves the AI mailbox too, or its old seat stays listed under the same name. */
    val registry = ClientRegistry(MemStore(),
        onSeen = { notifyCore.observe(it) },
        onRevoke = { notifyCore.mailbox.revoke(it) },
        onRotate = { notifyCore.mailbox.disconnect(it) }).also { it.addWithToken(mainToken, "기본") }
    val sessions = McpSessionIds()
    private lateinit var notifyCore: AiNotificationCore
    private val backend = HostBackend(sessionsRoot, briefs) { notifyCore }
    private val dispatcher: McpDispatcher

    init {
        notifyCore = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "kr.kivilab.appbot.jvmhost" }, sendGate = { null }, onWakeQueued = { _, _ -> })
        val log = SessionLog(sessionsRoot, "jvmhost")
        val recorder = McpSessionRecorder(registry, { log }, { _, _, _, _ -> HarnessVerdict("allow") }, { it in SessionTools.NAMES || LocalAiTools.owns(it) })
        val localAi = LocalAiTools(sessions::isLocal, { "host" })
        dispatcher = McpDispatcher(registry, sessions, notifyCore, localAi, recorder, backend)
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
        if (request.startsWith("POST /admin/list-required ")) {
            // QA-only: turn the phone's release behaviour on (a list is mandatory) and say why none was received, as RequiredSkillsSync does after a failed fetch
            if (!authorized) return respond(401, "")
            val o = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            registry.gate.listRequired = o.optBoolean("on", true)
            registry.gate.setRequired(null)
            o.optString("reason").takeIf { it.isNotEmpty() }?.let { registry.gate.setNotReceived(it) }
            return respond(200, "{\"listRequired\":${registry.gate.listRequired}}")
        }
        if (request.startsWith("POST /admin/pairing-ttl ")) {
            // QA-only switch for the opt-in pairing skills-lock receipt (the phone's app_settings_set "skills_lock_pairing")
            if (!authorized) return respond(401, "")
            val o = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            registry.gate.setSkillsLockPairingTtl(if (o.optBoolean("on", false)) McpActionGate.PAIRING_TTL_MS else 0L)
            return respond(200, "{\"pairingTtlMs\":${registry.gate.skillsLockPairingTtlMs}}")
        }
        if (request.startsWith("POST /admin/required ") || request.startsWith("POST /admin/receipt ")) {
            // QA-only stand-ins for what the phone's DeviceBridge does: cache the gateway's required-skill list, apply a gateway receipt frame
            if (!authorized) return respond(401, "")
            return if (request.startsWith("POST /admin/required ")) {
                val list = RequiredSkills.parse(body)
                if (list == null) respond(400, "{\"applied\":false}") else { registry.gate.setRequired(list); respond(200, "{\"applied\":true,\"version\":\"${list.version}\"}") }
            } else respond(200, JSONObject().put("applied", GateReceipts.apply(registry.gate, runCatching { JSONObject(body) }.getOrDefault(JSONObject()))).toString())
        }
        if (request.startsWith("POST /admin/token ") || request.startsWith("POST /admin/revoke ")) {
            // QA-only token management (the phone does this in its Settings screen), allowed for any valid token
            if (!authorized) return respond(401, "")
            val o = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            return if (request.startsWith("POST /admin/token ")) respond(200, JSONObject().put("token", registry.add(o.optString("name", "proof")).secret).toString())
            else { registry.revoke(ClientRegistry.digest(o.optString("token"))); respond(200, "{\"ok\":true}") }
        }
        if (!request.startsWith("POST /mcp ")) return respond(404, "")
        if (!authorized) return respond(401, "", mapOf("WWW-Authenticate" to "Bearer"))
        val token = presented!!
        val owner = SessionLog.ownerKey(token)
        val isInit = runCatching { JSONObject(body).optString("method") == "initialize" }.getOrDefault(false)
        val header = headers["mcp-session-id"]
        // MCP session ids are server-minted at an authenticated initialize and checked against THIS caller before anything else runs (as the phone does).
        val minted = if (isInit) sessions.open(owner) else null
        if (!isInit && header != null && !sessions.check(owner, header)) return respond(404, McpSessionIds.NOT_FOUND_BODY)
        val reply = dispatcher.dispatch(body, token, sessionHeader = minted ?: header)
        if (reply == null) return respond(202, "")
        respond(200, reply.toString(), if (minted != null) mapOf("Mcp-Session-Id" to minted) else emptyMap())
    } }

    private fun readN(inp: InputStream, n: Int): ByteArray { val out = ByteArray(n); var o = 0; while (o < n) { val r = inp.read(out, o, n - o); if (r < 0) break; o += r }; return out }
}

fun main(args: Array<String>) {
    val token = System.getenv("HOST_TOKEN")?.takeIf { it.length >= 16 } ?: error("set HOST_TOKEN (16+ chars)")
    val root = File(System.getenv("HOST_SESSIONS_DIR") ?: java.nio.file.Files.createTempDirectory("jvmhost-sessions").toString()).also { it.mkdirs() }
    val briefs = File(System.getenv("HOST_FILES_DIR") ?: java.nio.file.Files.createTempDirectory("jvmhost-files").toString()).also { it.mkdirs() }
    val server = ServerSocket(args.firstOrNull()?.toIntOrNull() ?: 0, 50, InetAddress.getByName("127.0.0.1"))
    val host = Host(token, root, briefs)
    println("READY ${server.localPort}"); System.out.flush()
    while (true) { val c = server.accept(); thread(isDaemon = true) { runCatching { host.serve(c) } } }
}
