package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** Where the named tokens live: SharedPreferences on the phone, memory or a file in the JVM host. */
interface TokenStore {
    /** The persisted named-token JSON array, or null when none was ever written. */
    fun read(): String?
    /** The pre-feature single global token, migrated once into a token named "기본". */
    fun legacyToken(): String?
    /** Persist [json]; false when it could not be written (the caller then fails loudly). */
    fun write(json: String): Boolean
}

/**
 * Per-AI named bearer tokens (step 7: identity) and the live per-token session state, with no Android types so the JVM host runs the very code the phone does.
 * The Cloudflare tunnel proves the request reached this phone; it says nothing about which AI called it. The old single global token becomes this store's
 * first entry, named "기본", on first access -- an already-connected client's token keeps working unchanged.
 *
 * Session state (clientInfo from the MCP `initialize` call, start time, tool-call count) is in-memory only and resets when the process restarts.
 * [onSeen] runs on every authenticated request (the pairing mailbox seat), [onRevoke] when a token is revoked, [onRotate] when one is rotated.
 */
class ClientRegistry(
    private val store: TokenStore,
    private val onSeen: (AiPairing) -> Unit = {},
    private val onRevoke: (String) -> Unit = {},
    private val onRotate: (String) -> Unit = {},
) {
    data class TokenEntry(val token: String, val name: String, val pairingId: String = AiPairing.newId())

    class Session(val tokenName: String, val startedAtEpochMs: Long) {
        @Volatile var clientInfo: JSONObject? = null
        @Volatile var lastToolCallAtEpochMs: Long? = null
        @Volatile var toolCallCount: Int = 0
        @Volatile var lockRefusals: Int = 0
    }

    private val sessions = ConcurrentHashMap<String, Session>() // keyed by token value

    /** The on-load and intent locks of every session on this registry. */
    val gate = McpActionGate()

    private fun generateToken(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun save(entries: List<TokenEntry>) {
        val arr = JSONArray()
        entries.forEach { arr.put(JSONObject().put("token", it.token).put("name", it.name).put("pairingId", it.pairingId)) }
        check(store.write(arr.toString())) { "Could not persist named pairings" }
    }

    /** All named tokens, migrating the legacy single token (if any) into one named "기본" entry. */
    @Synchronized fun list(): List<TokenEntry> {
        val raw = store.read()
        if (raw != null) {
            val arr = JSONArray(raw)
            val rawIds = (0 until arr.length()).map { arr.getJSONObject(it).optString("pairingId") }
            val ids = AiPairing.migrateIds(rawIds)
            val entries = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TokenEntry(o.getString("token"), o.getString("name"), ids[i])
            }
            if (rawIds != ids) save(entries)
            return entries
        }
        val legacy = store.legacyToken()
        val seeded = if (legacy != null) listOf(TokenEntry(legacy, "기본")) else emptyList()
        save(seeded)
        return seeded
    }

    /** Ensures at least one token exists (first run) and returns the full current list. */
    @Synchronized fun ensureAtLeastOne(): List<TokenEntry> {
        val current = list()
        if (current.isNotEmpty()) return current
        val seeded = listOf(TokenEntry(generateToken(), "기본"))
        save(seeded)
        return seeded
    }

    @Synchronized fun add(name: String): TokenEntry {
        val entry = TokenEntry(generateToken(), name)
        save(list() + entry)
        return entry
    }

    /** Adds a token with a caller-chosen value (the JVM host seeds its fixed QA token this way). */
    @Synchronized fun addWithToken(token: String, name: String): TokenEntry {
        val entry = TokenEntry(token, name)
        save(list() + entry)
        return entry
    }

    @Synchronized fun revoke(token: String) {
        val entries = list()
        val old = entries.singleOrNull { it.token == token } ?: return
        save(entries.filterNot { it.token == token })
        sessions.remove(token)
        onRevoke(old.pairingId)
    }

    @Synchronized fun <T> withNamed(token: String, block: (AiPairing) -> T): T? =
        list().singleOrNull { it.token == token }?.let { block(AiPairing(it.pairingId, it.name)) }

    @Synchronized fun rotate(token: String): TokenEntry? {
        val entries = list()
        val current = entries.singleOrNull { it.token == token } ?: return null
        val next = current.copy(token = generateToken())
        save(entries.map { if (it === current) next else it })
        sessions.remove(token)
        onRotate(current.pairingId)
        return next
    }

    fun nameFor(token: String): String? = list().firstOrNull { it.token == token }?.name

    fun isValid(token: String): Boolean = list().any { it.token == token }

    /** Called on every authenticated /mcp request; starts that token's session on first sight. */
    @Synchronized fun recordActivity(token: String, initializeClientInfo: JSONObject? = null) {
        val entry = list().singleOrNull { it.token == token } ?: return
        onSeen(AiPairing(entry.pairingId, entry.name))
        val s = sessions.getOrPut(token) { Session(tokenName = entry.name, startedAtEpochMs = System.currentTimeMillis()) }
        if (initializeClientInfo != null) s.clientInfo = initializeClientInfo
    }

    /** The clientInfo this token's last initialize carried (name, version), or null. */
    fun clientInfoFor(token: String): JSONObject? = sessions[token]?.clientInfo

    /** clientInfo per MCP session id: clients sharing one token must not rename each other's session files. */
    private val sessionClients = ConcurrentHashMap<String, JSONObject>()
    private val sessionClaudeIds = ConcurrentHashMap<String, String>()
    fun rememberSessionClient(session: String, info: JSONObject?, claudeId: String?) {
        if (sessionClients.size > 2048) { sessionClients.clear(); sessionClaudeIds.clear() }
        info?.let { sessionClients[session] = it }; claudeId?.let { sessionClaudeIds[session] = it }
    }
    fun clientInfoForSession(session: String?): JSONObject? = session?.let { sessionClients[it] }
    fun claudeSessionForSession(session: String?): String? = session?.let { sessionClaudeIds[it] }

    /** The Claude client's own session id, sent once at initialize; later rows of the same token reuse it. */
    private val claudeSessions = ConcurrentHashMap<String, String>()
    fun claudeSessionFor(token: String): String? = claudeSessions[token]
    fun rememberClaudeSession(token: String, id: String) { claudeSessions[token] = id }

    /** Count one on-load/intent-lock refusal against this token's live session (shown in /health sessions). */
    fun recordRefusal(token: String) { sessions[token]?.let { it.lockRefusals += 1 } }

    fun recordToolCall(token: String) {
        sessions[token]?.let {
            it.toolCallCount += 1
            it.lastToolCallAtEpochMs = System.currentTimeMillis()
        }
    }

    /** On-load lock: mark this session id as having received the on-load briefing. True only on the first call (fail-open if id is null). */
    fun markOnloadServed(id: String?): Boolean = gate.markOnloadServed(id)

    /** Live sessions this run only, typed for the Settings screen; never includes the token value itself. */
    fun liveSessions(): List<Session> = sessions.values.toList()

    /** Live sessions this run only -- never includes the token value itself. */
    fun sessionsJson(): JSONArray {
        val arr = JSONArray()
        sessions.values.forEach { s ->
            arr.put(
                JSONObject()
                    .put("name", s.tokenName)
                    .put("clientInfo", s.clientInfo ?: JSONObject.NULL)
                    .put("startedAtEpochMs", s.startedAtEpochMs)
                    .put("lastToolCallAtEpochMs", s.lastToolCallAtEpochMs ?: JSONObject.NULL)
                    .put("toolCallCount", s.toolCallCount)
                    .put("lockRefusals", s.lockRefusals)
            )
        }
        return arr
    }
}
