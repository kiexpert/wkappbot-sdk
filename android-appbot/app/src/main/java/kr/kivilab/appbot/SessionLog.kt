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
                  /** One-way key of the authenticated token (never the token): the owner of every file this caller writes. */ val ownerKey: String? = null,
                  /** The folder fixed for this caller's session at `initialize` ([CallerScope.client]). */ val client: String? = null) {
    /** One folder per client: the one fixed at `initialize`, else the package when known, else the MCP client name. */
    val folder: String get() = client ?: sanitize(pkg ?: name ?: "unknown")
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
    private val taken = LinkedHashSet<String>()

    /**
     * Keeps [values] (secrets taken out of a typing call) out of every row written from now on, whatever call shows them again:
     * a later screen read, a task's result, a notice. Held in memory only, the newest [HELD].
     */
    @Synchronized fun hide(values: List<String>) {
        values.filter { it.length >= 4 }.forEach { taken.remove(it); taken.add(it) }
        while (taken.size > HELD) taken.remove(taken.first())
    }

    // ids and hashes are ours, not text: they stay
    private fun scrub(v: Any): Any = when (v) {
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k -> o.put(k, if (k in KEPT) v.get(k) else scrub(v.get(k))) } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(scrub(v.get(i))) }
        is String -> taken.fold(v) { text, secret -> text.replace(secret, "***") }
        else -> if (v.toString() in taken) "***" else v
    }

    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
    fun soleClientOf(owner: String, sessionId: String): String? = SessionTools.soleClient(root, owner, sessionId)

    private fun dir(c: Caller) = File(root, c.folder).also { it.mkdirs() }
    /** A session id already owned by ANOTHER caller (same folder, same id) is never appended to: this caller gets its own `<id>-<key>` session. */
    private fun effId(c: Caller, sessionId: String): String {
        val base = Caller.sanitize(sessionId); val k = c.ownerKey ?: return base
        val owner = File(dir(c), "$base.owner")
        return if (owner.exists() && owner.readText().trim() != k) base + "-" + k else base
    }
    private fun active(c: Caller, sessionId: String) = File(dir(c), effId(c, sessionId) + ".jsonl")
    /** Claim ownership of the session ([id] is the effective id); the sidecar next to its files: files with no sidecar are hidden from every reader. */
    private fun claim(c: Caller, id: String) {
        val k = c.ownerKey ?: return
        val o = File(dir(c), "$id.owner"); if (!o.exists()) o.writeText(k)
    }

    /**
     * The last [n] non-blank lines of [f], read from the END in growing windows: a 5 MB session is never loaded whole
     * for the 20 rows the judge asks about. A window that starts mid-line drops its leading partial line.
     */
    private fun tailLines(f: File, n: Int): List<String> {
        if (n <= 0 || !f.exists()) return emptyList()
        val len = f.length()
        if (len <= 0L) return emptyList()
        var window = 64L * 1024
        while (true) {
            val cap = minOf(window, MAX_TAIL_BYTES)
            // one byte before the window tells whether the window starts on a line boundary ('\n') or mid-line
            val start = (len - cap).coerceAtLeast(0L).let { if (it > 0L) it - 1 else 0L }
            val size = (len - start).toInt()
            val buf = ByteArray(size)
            java.io.RandomAccessFile(f, "r").use { it.seek(start); it.readFully(buf) }
            var from = 0
            if (start > 0L) {
                if (buf[0] == '\n'.code.toByte()) from = 1
                else {
                    val nl = buf.indexOf('\n'.code.toByte())
                    if (nl < 0 && cap < MAX_TAIL_BYTES) { // the whole window is one cut line: widen it
                        window *= 4
                        continue
                    }
                    from = if (nl < 0) size else nl + 1
                }
            }
            val lines = String(buf, from, size - from, Charsets.UTF_8).split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }
            if (lines.size >= n || start == 0L || cap == MAX_TAIL_BYTES) return lines.takeLast(n)
            window *= 4
        }
    }

    private fun lastLineUuid(f: File): String? {
        val last = tailLines(f, 1).lastOrNull() ?: return null
        return runCatching { JSONObject(last).optString("uuid").ifEmpty { null } }.getOrNull()
    }

    /** The highest-numbered rotation `base.<n>.jsonl` of [base] in [dir]; n is compared as a number, so 10 comes after 9. */
    private fun newestRotation(dir: File, base: String): File? =
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") && it.name.startsWith("$base.") }
            ?.mapNotNull { f -> f.name.removePrefix("$base.").removeSuffix(".jsonl").toIntOrNull()?.takeIf { it >= 1 }?.let { n -> n to f } }
            ?.maxByOrNull { it.first }?.second

    @Synchronized private fun write(c: Caller, sessionId: String, type: String, role: String?, content: JSONArray?, extra: JSONObject? = null) {
        // one owner-sidecar lookup per row (the effective id was resolved three times per write before)
        val id = effId(c, sessionId) // rotated files carry the EFFECTIVE id, so they map to this caller's own owner sidecar
        val file = File(dir(c), id + ".jsonl")
        claim(c, id)
        val key = c.folder + "/" + file.name
        if (file.exists() && file.length() >= maxBytes) {
            var n = 1
            while (File(file.parentFile, id + "." + n + ".jsonl").exists()) n++
            file.renameTo(File(file.parentFile, id + "." + n + ".jsonl"))
        }
        val parent = lastUuid[key] ?: lastLineUuid(file) ?: newestRotation(file.parentFile, id)?.let { lastLineUuid(it) }
        val uuid = newUuid()
        val row = JSONObject().put("type", type).put("uuid", uuid).put("parentUuid", parent ?: JSONObject.NULL)
            .put("sessionId", sessionId).put("timestamp", iso(clock())).put("cwd", "appbot://" + (c.pkg ?: c.name ?: "unknown"))
            .put("version", appVersion).put("appbotClient", c.json())
        if (role != null && content != null) row.put("message", JSONObject().put("role", role).put("content", scrub(content)))
        extra?.keys()?.forEach { row.put(it, if (it in KEPT) extra.get(it) else scrub(extra.get(it))) }
        file.appendText(row.toString() + "\n")
        lastUuid[key] = uuid
    }

    /** How many record files are stored (every caller's, rotated ones too). */
    fun recordCount(): Int = records().count { it.name.endsWith(".jsonl") }

    /** Counts [clearRecords], so what was read from the files is read again. */
    @Volatile var clears = 0
        private set

    /** Deletes every stored record. Only the owner's button in Settings calls this: no tool does, and nothing does by itself. */
    @Synchronized fun clearRecords(): Int {
        val n = recordCount()
        records().forEach { it.delete() }
        lastUuid.clear()
        clears++
        return n
    }

    private fun records() = root.walkTopDown().filter { it.isFile && (it.name.endsWith(".jsonl") || it.name.endsWith(".owner") || it.name.endsWith(".client")) }.toList()

    /** The last [n] rows of this caller's active session file, for the guard. Read from the tail, and serialized with writes so a row still being appended is never read half-written. */
    @Synchronized fun recent(c: Caller, sessionId: String, n: Int = 20): List<JSONObject> = runCatching {
        tailLines(active(c, sessionId), n).mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
    }.getOrDefault(emptyList())

    fun recordInit(c: Caller, sessionId: String, protocolVersion: String, clientInfo: JSONObject?) =
        write(c, sessionId, "system", null, null, JSONObject().put("subtype", "init").put("protocolVersion", protocolVersion)
            .put("clientInfo", clientInfo?.let { Redact.json(it) } ?: JSONObject.NULL))

    /** A skill read or search that counted for the locks ([SkillReceiptLog]); the gateway answers those itself, so no tool row shows them. */
    fun recordSkillReceipt(c: Caller, sessionId: String, receipt: JSONObject) =
        write(c, sessionId, "system", null, null, JSONObject(receipt.toString()).put("subtype", "skill_receipt"))

    /** Those rows of every session of [client] that [owner] wrote, from files touched since [sinceMs]; a pulled file (it has a `.client` sidecar) never counts. */
    fun receiptRows(owner: String, client: String, sinceMs: Long): List<JSONObject> =
        File(root, client).listFiles { f -> f.isFile && f.name.endsWith(".jsonl") && f.lastModified() >= sinceMs }.orEmpty()
            .filter { SessionTools.ownedBy(it, owner) && !SessionTools.pulled(it) }.flatMap { f ->
                runCatching { f.useLines { l -> l.filter { "\"skill_receipt\"" in it }.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                    .filter { it.optString("subtype") == "skill_receipt" }.toList() } }.getOrDefault(emptyList())
            }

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

    /** The notify body or prompt text of a call, when the tool carries one. */
    private fun bodyText(args: JSONObject): String? = listOf("text", "prompt", "body", "message").firstNotNullOfOrNull { k -> args.optString(k).takeIf { it.isNotEmpty() } }

    companion object {
        private const val HELD = 64
        /** The largest tail window [tailLines] ever holds in memory (far above one rotated 5 MB file). */
        private const val MAX_TAIL_BYTES = 16L * 1024 * 1024
        private val KEPT = setOf("type", "id", "tool_use_id", "toolUseId", "claudeToolUseId", "argsSha256")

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
    // 40+ hex in free text = token / sha256 / key (the Worker fixture pins this). A git sha stays readable only under a sha-named key (see gitShaKey).
    private val longHex = Regex("\\b[0-9a-fA-F]{40,}\\b")
    private val gitShaKey = Regex("(?i)(^|[_-])(sha|oid|commit|head|rev)([_-]|$)|sha$|_sha_")
    private val gitSha = Regex("^[0-9a-fA-F]{7,40}$")
    private fun tag(s: String) = "sha256:" + SessionLog.sha(s).take(12)
    private val userInfo = Regex("(?<=://)[^/?#\\s@:]+:[^/?#\\s@]+(?=@)")
    private val cardRun = Regex("(?<![0-9])[0-9](?:[ -]?[0-9]){12,18}(?![0-9])")
    private val resident = Regex("(?<![0-9])[0-9]{6}[- ]?[1-8][0-9]{6}(?![0-9])")
    private val longToken = Regex("[A-Za-z0-9_+=.-]{24,}")
    private fun luhn(digits: String) = digits.reversed().mapIndexed { i, c ->
        val d = c - '0'
        if (i % 2 == 0) d else if (d > 4) d * 2 - 9 else d * 2
    }.sum() % 10 == 0

    /** Typed text that may be a key: a token shape, a card or resident number, or a one-time code and nothing else. */
    fun keyLike(s: String): Boolean = string(s) != s || PendingCodeFlows.extractCode(s.trim()) == s.trim() && s.isNotBlank() ||
        cardRun.findAll(s).any { m -> luhn(m.value.filter(Char::isDigit)) } || resident.containsMatchIn(s) ||
        longToken.findAll(s).any { m -> m.value.any(Char::isDigit) && m.value.any(Char::isLetter) }

    fun string(s: String): String = s.replace(userInfo, "***").replace(bearer) { it.groupValues[1] + tag(it.groupValues[2]) }.replace(longHex) { tag(it.value) }
    fun json(v: Any?): Any? = when (v) {
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k ->
            val x = v.get(k)
            o.put(k, when {
                x is String && secretKey.containsMatchIn(k) -> tag(x)
                x is String && gitShaKey.containsMatchIn(k) && gitSha.matches(x) -> x // expected_head_sha etc.: a git sha is evidence, not a secret
                else -> json(x)
            })
        } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(json(v.get(i))) }
        is String -> string(v)
        else -> v
    }
    fun json(o: JSONObject): JSONObject = json(o as Any?) as JSONObject
}

/** session_list / session_read: own app only (files/sessions), paged, no path can leave that folder. */
object SessionTools {
    const val LIST_DEFAULT = 50
    const val LIST_MAX = 500
    val NAMES = setOf("session_list", "session_read", "session_pull", "session_export")
    private val SAFE = Regex("^[A-Za-z0-9._-]{1,128}$")
    val TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("session_list", "List the recorded caller sessions of this app (files under files/sessions, one folder per calling app), newest first, " +
            "$LIST_DEFAULT at a time (limit up to $LIST_MAX). When more are left the answer has nextOffset: pass it as offset.",
            JSONObject().put("limit", JSONObject().put("type", "integer")).put("offset", JSONObject().put("type", "integer"))),
        Triple("session_read", "Read one session file in pages of complete JSONL lines (the export path): client, file, offset (bytes), maxBytes (at most 262144).",
            JSONObject().put("client", JSONObject().put("type", "string")).put("file", JSONObject().put("type", "string"))
                .put("offset", JSONObject().put("type", "integer")).put("maxBytes", JSONObject().put("type", "integer"))),
        Triple("session_export", "Count every owned session file (rows, tool_use, tool_result, unmatched, init row present) and flag session ids that appear under two client folders. Page the redacted lines themselves with session_read (client, file, offset).", JSONObject()),
        Triple("session_pull", "Pull the session files the Cloudflare Worker recorded (GET /v1/sessions, needs a pairing token with the sessions.read scope) into files/sessions/wksig-<label>/. baseUrl (https) and token are used for the requests only and never stored, unless gate=true: then the same pairing (scope gate.answer) also starts the app gate, which answers the Worker's gate requests with harness-core; the token is then kept encrypted until gate=false.",
            JSONObject().put("baseUrl", JSONObject().put("type", "string")).put("token", JSONObject().put("type", "string")).put("gate", JSONObject().put("type", "boolean"))),
    )
    fun call(root: File, name: String, args: JSONObject, scope: CallerScope?): JSONObject? =
        answer(root, name, args, scope)?.also { if (scope?.numbered == false) it.put("note", CallerScope.NUMBERLESS_NOTE) }

    private fun answer(root: File, name: String, args: JSONObject, scope: CallerScope?): JSONObject? = when (name) {
        "session_list" -> list(root, scope, args.optInt("limit", LIST_DEFAULT), args.optInt("offset", 0))
        "session_read" -> read(root, args, scope)
        "session_export" -> SessionExport.manifest(root, scope)
        "session_pull" -> SessionPull.pull(root, args.optString("baseUrl"), args.optString("token"), scope)
        else -> null
    }
    /** `<id>.<n>.jsonl` and `<id>.jsonl` share the owner sidecar `<id>.owner`. */
    fun ownerFileFor(f: File): File = File(f.parentFile, f.name.removeSuffix(".jsonl").replace(Regex("\\.\\d+$"), "") + ".owner")
    /** True only when the file has an owner sidecar naming this caller; no caller key or no sidecar means no. */
    fun ownedBy(f: File, callerKey: String?): Boolean =
        callerKey != null && ownerFileFor(f).let { o -> o.isFile && o.readText().trim() == callerKey }
    fun pulled(f: File): Boolean = ownerFileFor(f).let { File(it.parentFile, it.name.removeSuffix(".owner") + ".client") }.exists()
    /** The client a record belongs to: its `<id>.client` sidecar (pulled files), else the folder it was written to. */
    fun clientOf(f: File): String = ownerFileFor(f).let { File(it.parentFile, it.name.removeSuffix(".owner") + ".client") }
        .let { if (it.isFile) it.readText().trim() else f.parentFile.name }
    /**
     * THE rule of every road that reads recordings: the caller's owner key AND its own client. A caller of client
     * [CallerScope.UNKNOWN] shares that folder with strangers, so it reads only the record of its own session.
     */
    fun visible(f: File, scope: CallerScope?): Boolean {
        if (scope == null || !ownedBy(f, scope.owner) || clientOf(f) != scope.client) return false
        if (scope.client != CallerScope.UNKNOWN) return true
        val id = ownerFileFor(f).name.removeSuffix(".owner")
        val mine = Caller.sanitize(scope.session ?: return false)
        return id == mine || id == "$mine-${scope.owner}"
    }
    fun list(root: File, scope: CallerScope?, limit: Int = LIST_DEFAULT, offset: Int = 0): JSONObject {
        // the time is read once per file: a file being written must not move while the list is sorted
        val mine = root.listFiles()?.filter { it.isDirectory }?.flatMap { d ->
            d.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") && visible(it, scope) }
                ?.map { Triple(d.name, it, it.lastModified()) }.orEmpty()
        }.orEmpty().sortedWith(compareByDescending<Triple<String, File, Long>> { it.third }.thenBy { it.first }.thenBy { it.second.name })
        val from = offset.coerceIn(0, mine.size)
        val page = mine.subList(from, from + minOf(limit.coerceIn(1, LIST_MAX), mine.size - from))
        val out = JSONArray()
        page.forEach { (client, f, modified) ->
            out.put(JSONObject().put("client", client).put("file", f.name).put("bytes", f.length()).put("modifiedAt", modified))
        }
        val result = JSONObject().put("ok", true).put("sessions", out).put("total", mine.size)
        if (from + page.size < mine.size) result.put("nextOffset", from + page.size)
        return result
    }
    /** The one client whose record of [sessionId] this owner holds; null when none or several do. */
    fun soleClient(root: File, owner: String, sessionId: String): String? =
        root.listFiles()?.filter { it.isDirectory }?.map { File(it, "${Caller.sanitize(sessionId)}.jsonl") }
            ?.filter { it.isFile && ownedBy(it, owner) }?.map { clientOf(it) }?.filter { it != CallerScope.UNKNOWN }?.distinct()?.singleOrNull()

    fun read(root: File, args: JSONObject, scope: CallerScope?): JSONObject {
        val client = args.optString("client"); val file = args.optString("file")
        if (!SAFE.matches(client) || !SAFE.matches(file) || client.startsWith(".") || file.startsWith(".")) return JSONObject().put("ok", false).put("error", "invalid_arguments").put("message", "client and file must be names from session_list")
        val f = File(File(root, client), file)
        // a file of another caller answers exactly like a missing one
        if (!f.isFile || f.canonicalFile.parentFile?.parentFile?.canonicalPath != root.canonicalPath || !visible(f, scope)) return JSONObject().put("ok", false).put("error", "not_found")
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
