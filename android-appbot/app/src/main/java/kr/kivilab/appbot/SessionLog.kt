package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Who called: from the MCP initialize clientInfo, and (when the OS lets this app read it) the calling package from the socket's owning uid. */
data class Caller(val name: String? = null, val version: String? = null, val pkg: String? = null, val uid: Int? = null, val claudeSessionId: String? = null,
                  /** One-way key of the authenticated token (never the token): the owner of every file this caller writes. */ val ownerKey: String? = null) {
    /** One folder per caller: the package when known, else the MCP client name. */
    val folder: String get() = sanitize(pkg ?: name ?: "unknown")
    fun json(): JSONObject = JSONObject().put("name", name ?: JSONObject.NULL).put("version", version ?: JSONObject.NULL)
        .put("package", pkg ?: JSONObject.NULL).put("uid", uid ?: JSONObject.NULL).also { o -> claudeSessionId?.let { o.put("claudeSessionId", it) } }
    companion object { fun sanitize(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "unknown" }.trimStart('.') .ifEmpty { "unknown" } }
}

/** Resolves the owner of a loopback connection from /proc/net/tcp (and tcp6). Android 10+ may refuse the read for an ordinary app; then the caller is known by clientInfo alone. */
object CallerResolver {
    /** The uid of the socket whose LOCAL port is [clientPort] and REMOTE port is [serverPort] (the client's side of a loopback connection). */
    fun uidFromProcNet(text: String, clientPort: Int, serverPort: Int): Int? {
        for (line in text.lineSequence().drop(1)) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 8) continue
            val local = f[1].substringAfterLast(':').toIntOrNull(16) ?: continue
            val remote = f[2].substringAfterLast(':').toIntOrNull(16) ?: continue
            if (local == clientPort && remote == serverPort) return f[7].toIntOrNull()
        }
        return null
    }
    fun resolveUid(clientPort: Int, serverPort: Int, read: (String) -> String? = { p -> runCatching { File(p).readText() }.getOrNull() }): Int? {
        for (p in listOf("/proc/net/tcp6", "/proc/net/tcp")) {
            val t = read(p) ?: continue
            uidFromProcNet(t, clientPort, serverPort)?.let { return it }
        }
        return null
    }
    fun packageFor(ctx: android.content.Context, uid: Int): String? =
        runCatching { ctx.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: ctx.packageManager.getNameForUid(uid) }.getOrNull()
}

/**
 * One append-only JSONL per caller session, in Claude Code's transcript shape so the harness readers (wkhippo and friends) read it unchanged:
 *   files/sessions/<package-or-client>/<sessionId>.jsonl, one JSON object per line, type user|assistant|system, uuid, parentUuid chain,
 *   message {role, content[]} with tool_use / tool_result / text blocks, plus appbotClient {name, version, package, uid}.
 * Secrets are redacted before anything is written. The app records only what passes through ITS tools: a client's turns that never reach
 * a tool are invisible to it. At [maxBytes] the file is renamed to <sessionId>.<n>.jsonl and a new <sessionId>.jsonl continues the chain.
 */
class SessionLog(private val root: File, private val appVersion: String, private val maxBytes: Long = 5L * 1024 * 1024,
                 private val clock: () -> Long = { System.currentTimeMillis() },
                 private val newUuid: () -> String = { UUID.randomUUID().toString() }) {
    private val lastUuid = HashMap<String, String?>()

    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
    private fun dir(c: Caller) = File(root, c.folder).also { it.mkdirs() }
    /** A session id already owned by ANOTHER caller (same folder, same id) is never appended to: this caller gets its own `<id>-<key>` session. */
    private fun effId(c: Caller, sessionId: String): String {
        val base = Caller.sanitize(sessionId); val k = c.ownerKey ?: return base
        val owner = File(dir(c), "$base.owner")
        return if (owner.exists() && owner.readText().trim() != k) base + "-" + k else base
    }
    private fun active(c: Caller, sessionId: String) = File(dir(c), effId(c, sessionId) + ".jsonl")
    /** Claim ownership of the session (the sidecar next to its files); files with no sidecar are hidden from every reader. */
    private fun claim(c: Caller, sessionId: String) {
        val k = c.ownerKey ?: return
        val o = File(dir(c), effId(c, sessionId) + ".owner"); if (!o.exists()) o.writeText(k)
    }

    private fun lastLineUuid(f: File): String? {
        if (!f.exists() || f.length() == 0L) return null
        val last = f.readLines().lastOrNull { it.isNotBlank() } ?: return null
        return runCatching { JSONObject(last).optString("uuid").ifEmpty { null } }.getOrNull()
    }

    @Synchronized private fun write(c: Caller, sessionId: String, type: String, role: String?, content: JSONArray?, extra: JSONObject? = null) {
        val file = active(c, sessionId)
        claim(c, sessionId)
        val key = c.folder + "/" + file.name
        val base = effId(c, sessionId) // rotated files carry the EFFECTIVE id, so they map to this caller's own owner sidecar
        if (file.exists() && file.length() >= maxBytes) {
            var n = 1
            while (File(file.parentFile, base + "." + n + ".jsonl").exists()) n++
            file.renameTo(File(file.parentFile, base + "." + n + ".jsonl"))
        }
        val parent = lastUuid[key] ?: lastLineUuid(file) ?: file.parentFile.listFiles()?.filter { it.name.startsWith(base + ".") && it.name != file.name }
            ?.maxByOrNull { it.name }?.let { lastLineUuid(it) }
        val uuid = newUuid()
        val row = JSONObject().put("type", type).put("uuid", uuid).put("parentUuid", parent ?: JSONObject.NULL)
            .put("sessionId", sessionId).put("timestamp", iso(clock())).put("cwd", "appbot://" + (c.pkg ?: c.name ?: "unknown"))
            .put("version", appVersion).put("appbotClient", c.json())
        if (role != null && content != null) row.put("message", JSONObject().put("role", role).put("content", content))
        extra?.keys()?.forEach { row.put(it, extra.get(it)) }
        file.appendText(row.toString() + "\n")
        lastUuid[key] = uuid
    }

    /** The last [n] rows of this caller's active session file, for the guard. */
    fun recent(c: Caller, sessionId: String, n: Int = 20): List<JSONObject> = runCatching {
        val f = active(c, sessionId)
        if (!f.exists()) emptyList() else f.readLines().filter { it.isNotBlank() }.takeLast(n).mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
    }.getOrDefault(emptyList())

    fun recordInit(c: Caller, sessionId: String, protocolVersion: String, clientInfo: JSONObject?) =
        write(c, sessionId, "system", null, null, JSONObject().put("subtype", "init").put("protocolVersion", protocolVersion)
            .put("clientInfo", clientInfo?.let { Redact.json(it) } ?: JSONObject.NULL))

    /** An incoming tools/call: an assistant row with a tool_use block (the caller is the one speaking). */
    fun recordToolUse(c: Caller, sessionId: String, rpcId: String, name: String, args: JSONObject, claudeToolUseId: String? = null) {
        // argsSha256 = sha256 of the canonical JSON of the args BEFORE redaction (same as the Worker), so a matcher can compare without seeing a secret.
        val block = JSONObject().put("type", "tool_use").put("id", rpcId).put("name", name).put("input", Redact.json(args)).put("argsSha256", sha(Canonical.json(args)))
        claudeToolUseId?.takeIf { it.isNotEmpty() }?.let { block.put("claudeToolUseId", it) }
        write(c, sessionId, "assistant", "assistant", JSONArray().put(block))
        bodyText(args)?.let { write(c, sessionId, "assistant", "assistant", JSONArray().put(JSONObject().put("type", "text").put("text", Redact.string(it)))) }
    }

    /** Its reply: a user row with the matching tool_result block. */
    fun recordToolResult(c: Caller, sessionId: String, rpcId: String, result: JSONObject) {
        val texts = result.optJSONArray("content")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("text")?.takeIf { s -> s.isNotEmpty() } } } ?: emptyList()
        val text = if (texts.isNotEmpty()) texts.joinToString("\n") else result.toString()
        write(c, sessionId, "user", "user", JSONArray().put(JSONObject().put("type", "tool_result").put("tool_use_id", rpcId)
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", Redact.string(text)))).put("is_error", result.optBoolean("isError", false))))
    }

    fun recordText(c: Caller, sessionId: String, role: String, text: String) =
        write(c, sessionId, role, role, JSONArray().put(JSONObject().put("type", "text").put("text", Redact.string(text))))

    /** One harness-core guard decision, recorded next to the call it judged. */
    fun recordVerdict(c: Caller, sessionId: String, rpcId: String, verdict: String, text: String, skill: String?, verdictSource: String? = null, coreVersion: String? = null) =
        write(c, sessionId, "system", null, null, JSONObject().put("subtype", "harness_verdict").put("toolUseId", rpcId).put("verdict", verdict)
            .put("text", Redact.string(text)).put("skill", skill ?: JSONObject.NULL)
            .also { o -> verdictSource?.let { o.put("verdictSource", it) }; coreVersion?.let { o.put("coreVersion", it) } })

    /** The harness gate's view of this caller session: its own record stream (rotated segments included) and the file of the core's judge state. */
    fun reviewSource(c: Caller, sessionId: String): ReviewSource = SegmentedJsonlSource("appbot-session", dir(c), effId(c, sessionId))
    fun reviewState(c: Caller, sessionId: String): File = File(dir(c), effId(c, sessionId) + ".review.json")

    /** One gate run that found something, recorded next to the call it judged: verdict "block" when it refused the call, else "warn". */
    fun recordReview(c: Caller, sessionId: String, rpcId: String, outcome: ReviewOutcome) =
        write(c, sessionId, "system", null, null, JSONObject().put("subtype", "harness_review").put("toolUseId", rpcId)
            .put("verdict", if (outcome.block) "block" else "warn").put("mode", outcome.mode)
            .put("evaluated", outcome.evaluated).put("matched", outcome.warnings.length()).put("warnings", Redact.json(outcome.warnings as Any?))
            .put("text", Redact.string(outcome.text)))

    /** The notify body or prompt text of a call, when the tool carries one. */
    private fun bodyText(args: JSONObject): String? = listOf("text", "prompt", "body", "message").firstNotNullOfOrNull { k -> args.optString(k).takeIf { it.isNotEmpty() } }

    companion object {
        /** A stable UUID for a caller session when the client sends no Mcp-Session-Id. */
        fun derivedSessionId(token: String, clientName: String?): String =
            UUID.nameUUIDFromBytes(("appbot-session|" + sha(token) + "|" + (clientName ?: "")).toByteArray()).toString()
        /** A one-way, short key of an authenticated token: the identity session files are scoped to. */
        fun ownerKey(token: String): String = sha("appbot-owner|$token").take(16)
        fun sha(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** Canonical JSON, byte for byte the same as the Worker's JSON.stringify with sorted keys: no whitespace, UTF-8 text raw, control characters as \u00xx. */
object Canonical {
    fun json(v: Any?): String = StringBuilder().also { write(it, v) }.toString()
    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null, JSONObject.NULL -> sb.append("null")
            is JSONObject -> { sb.append('{'); v.keys().asSequence().toList().sorted().forEachIndexed { i, k -> if (i > 0) sb.append(','); str(sb, k); sb.append(':'); write(sb, v.get(k)) }; sb.append('}') }
            is JSONArray -> { sb.append('['); for (i in 0 until v.length()) { if (i > 0) sb.append(','); write(sb, v.get(i)) }; sb.append(']') }
            is String -> str(sb, v)
            is Boolean, is Int, is Long -> sb.append(v.toString())
            is Number -> sb.append(if (v.toDouble() % 1.0 == 0.0 && Math.abs(v.toDouble()) < 1e15) v.toLong().toString() else v.toString())
            else -> str(sb, v.toString())
        }
    }
    private fun str(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) when {
            ch == '"' -> sb.append("\\\"")
            ch == '\\' -> sb.append("\\\\")
            ch == '\b' -> sb.append("\\b"); ch == '\u000C' -> sb.append("\\f"); ch == '\n' -> sb.append("\\n"); ch == '\r' -> sb.append("\\r"); ch == '\t' -> sb.append("\\t")
            ch < ' ' -> sb.append("\\u%04x".format(ch.code))
            else -> sb.append(ch)
        }
        sb.append('"')
    }
}

/** Redaction: a secret never reaches the file; it becomes `sha256:<12 hex>` so two rows can still be matched. */
object Redact {
    private val secretKey = Regex("(?i)(token|authorization|password|passwd|secret|api[_-]?key|bearer|credential|cookie|private[_-]?key)")
    private val bearer = Regex("(?i)(bearer\\s+)([A-Za-z0-9._~+/=-]{8,})")
    private val longHex = Regex("\\b[0-9a-fA-F]{40,}\\b")
    private fun tag(s: String) = "sha256:" + SessionLog.sha(s).take(12)
    fun string(s: String): String = s.replace(bearer) { it.groupValues[1] + tag(it.groupValues[2]) }.replace(longHex) { tag(it.value) }
    fun json(v: Any?): Any? = when (v) {
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k ->
            val x = v.get(k)
            o.put(k, if (x is String && secretKey.containsMatchIn(k)) tag(x) else json(x))
        } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(json(v.get(i))) }
        is String -> string(v)
        else -> v
    }
    fun json(o: JSONObject): JSONObject = json(o as Any?) as JSONObject
}

/** session_list / session_read: own app only (files/sessions), paged, no path can leave that folder. */
object SessionTools {
    val NAMES = setOf("session_list", "session_read", "session_pull")
    private val SAFE = Regex("^[A-Za-z0-9._-]{1,128}$")
    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("session_list", "List the recorded caller sessions of this app (files under files/sessions, one folder per calling app).", JSONObject()),
        Triple("session_read", "Read one session file in pages of complete JSONL lines (the export path): client, file, offset (bytes), maxBytes (at most 262144).",
            JSONObject().put("client", JSONObject().put("type", "string")).put("file", JSONObject().put("type", "string"))
                .put("offset", JSONObject().put("type", "integer")).put("maxBytes", JSONObject().put("type", "integer"))),
        Triple("session_pull", "Pull the session files the Cloudflare Worker recorded (GET /v1/sessions, needs a pairing token with the sessions.read scope) into files/sessions/wksig-<label>/. baseUrl (https) and token are used for the requests only and never stored, unless gate=true: then the same pairing (scope gate.answer) also starts the app gate, which answers the Worker's gate requests with harness-core; the token is then kept encrypted until gate=false.",
            JSONObject().put("baseUrl", JSONObject().put("type", "string")).put("token", JSONObject().put("type", "string")).put("gate", JSONObject().put("type", "boolean"))),
    )
    fun call(root: File, name: String, args: JSONObject, callerKey: String?): JSONObject? = when (name) {
        "session_list" -> list(root, callerKey)
        "session_read" -> read(root, args, callerKey)
        "session_pull" -> SessionPull.pull(root, args.optString("baseUrl"), args.optString("token"), callerKey)
        else -> null
    }
    /** `<id>.<n>.jsonl` and `<id>.jsonl` share the owner sidecar `<id>.owner`. */
    fun ownerFileFor(f: File): File = File(f.parentFile, f.name.removeSuffix(".jsonl").replace(Regex("\\.\\d+$"), "") + ".owner")
    /** True only when the file has an owner sidecar naming this caller; no caller key or no sidecar means no. */
    fun ownedBy(f: File, callerKey: String?): Boolean =
        callerKey != null && ownerFileFor(f).let { o -> o.isFile && o.readText().trim() == callerKey }
    fun list(root: File, callerKey: String?): JSONObject {
        val out = JSONArray()
        root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { d ->
            d.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") && ownedBy(it, callerKey) }?.sortedBy { it.name }?.forEach { f ->
                out.put(JSONObject().put("client", d.name).put("file", f.name).put("bytes", f.length()).put("modifiedAt", f.lastModified()))
            }
        }
        return JSONObject().put("ok", true).put("sessions", out)
    }
    fun read(root: File, args: JSONObject, callerKey: String?): JSONObject {
        val client = args.optString("client"); val file = args.optString("file")
        if (!SAFE.matches(client) || !SAFE.matches(file) || client.startsWith(".") || file.startsWith(".")) return JSONObject().put("ok", false).put("error", "invalid_arguments").put("message", "client and file must be names from session_list")
        val f = File(File(root, client), file)
        // a file of another caller answers exactly like a missing one
        if (!f.isFile || f.canonicalFile.parentFile?.parentFile?.canonicalPath != root.canonicalPath || !ownedBy(f, callerKey)) return JSONObject().put("ok", false).put("error", "not_found")
        val offset = args.optLong("offset", 0).coerceAtLeast(0)
        val max = args.optInt("maxBytes", 65536).coerceIn(1024, 262144)
        val bytes = f.length()
        if (offset >= bytes) return JSONObject().put("ok", true).put("text", "").put("nextOffset", bytes).put("done", true)
        val buf = ByteArray(minOf(max.toLong(), bytes - offset).toInt())
        java.io.RandomAccessFile(f, "r").use { it.seek(offset); it.readFully(buf) }
        var end = buf.size
        if (offset + buf.size < bytes) { val nl = buf.lastIndexOf('\n'.code.toByte()); if (nl >= 0) end = nl + 1 else return JSONObject().put("ok", false).put("error", "line_too_long").put("message", "raise maxBytes") }
        val next = offset + end
        return JSONObject().put("ok", true).put("text", String(buf, 0, end, Charsets.UTF_8)).put("nextOffset", next).put("done", next >= bytes)
    }
}

/** The app-wide session log under files/sessions. */
object SessionLogs {
    @Volatile private var log: SessionLog? = null
    fun root(ctx: android.content.Context): File = File(ctx.filesDir, "sessions")
    fun get(ctx: android.content.Context): SessionLog = log ?: synchronized(this) {
        log ?: SessionLog(root(ctx), BuildConfig.VERSION_NAME).also { log = it }
    }
}
