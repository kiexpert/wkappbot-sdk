package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-AI named bearer tokens (step 7: identity). The Cloudflare tunnel proves the request reached
 * this phone; it says nothing about which AI called it. The old single global token
 * (McpServer.KEY_TOKEN) becomes this store's first entry, named "기본", on first access -- an
 * already-connected client's token keeps working unchanged.
 *
 * Session state (clientInfo from the MCP `initialize` call, start time, tool-call count) is
 * in-memory only and resets when the service restarts: this server answers one HTTP request per
 * connection, not a persistent session, so "session" here means "activity under this token since
 * the foreground service last started" -- exactly what the owner's Eye overlay and the Connected
 * AIs settings page need to show live.
 */
object ClientSessions {
    private const val KEY_TOKENS = "named_tokens" // JSON array: [{"token":"...","name":"..."}]

    data class TokenEntry(val token: String, val name: String, val pairingId: String = AiPairing.newId())

    class Session(
        val tokenName: String,
        val startedAtEpochMs: Long,
    ) {
        @Volatile var clientInfo: JSONObject? = null
        @Volatile var lastToolCallAtEpochMs: Long? = null
        @Volatile var toolCallCount: Int = 0
        @Volatile var lockRefusals: Int = 0
    }

    private val sessions = ConcurrentHashMap<String, Session>() // keyed by token value

    // On-load briefing lock: track which MCP session ids have been served the agent-on-load briefing text.
    // Returns true only on the first call with each unique session id (fail-open if session id is null).
    val gate = McpActionGate()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)

    private fun generateToken(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun save(ctx: Context, entries: List<TokenEntry>) {
        val arr = JSONArray()
        entries.forEach { arr.put(JSONObject().put("token", it.token).put("name", it.name).put("pairingId", it.pairingId)) }
        check(prefs(ctx).edit().putString(KEY_TOKENS, arr.toString()).commit()) { "Could not persist named pairings" }
    }

    /** All named tokens, migrating the legacy single token (if any) into one named "기본" entry. */
    @Synchronized fun list(ctx: Context): List<TokenEntry> {
        val p = prefs(ctx)
        val raw = p.getString(KEY_TOKENS, null)
        if (raw != null) {
            val arr = JSONArray(raw)
            val rawIds = (0 until arr.length()).map { arr.getJSONObject(it).optString("pairingId") }
            val ids = AiPairing.migrateIds(rawIds)
            val entries = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TokenEntry(o.getString("token"), o.getString("name"), ids[i])
            }
            if (rawIds != ids) save(ctx, entries)
            return entries
        }
        val legacy = p.getString(McpServer.KEY_TOKEN, null)
        val seeded = if (legacy != null) listOf(TokenEntry(legacy, "기본")) else emptyList()
        save(ctx, seeded)
        return seeded
    }

    /** Ensures at least one token exists (first run) and returns the full current list. */
    @Synchronized fun ensureAtLeastOne(ctx: Context): List<TokenEntry> {
        val current = list(ctx)
        if (current.isNotEmpty()) return current
        val seeded = listOf(TokenEntry(generateToken(), "기본"))
        save(ctx, seeded)
        return seeded
    }

    @Synchronized fun add(ctx: Context, name: String): TokenEntry {
        val entry = TokenEntry(generateToken(), name)
        save(ctx, list(ctx) + entry)
        return entry
    }

    @Synchronized fun revoke(ctx: Context, token: String) {
        val entries = list(ctx)
        val old = entries.singleOrNull { it.token == token } ?: return
        save(ctx, entries.filterNot { it.token == token })
        sessions.remove(token)
        AiNotificationTools.mailbox.revoke(old.pairingId)
    }

    @Synchronized internal fun <T> withNamed(ctx: Context, token: String, block: (AiPairing) -> T): T? =
        list(ctx).singleOrNull { it.token == token }?.let { block(AiPairing(it.pairingId, it.name)) }

    @Synchronized internal fun rotate(ctx: Context, token: String): TokenEntry? {
        val entries = list(ctx)
        val current = entries.singleOrNull { it.token == token } ?: return null
        val next = current.copy(token = generateToken())
        save(ctx, entries.map { if (it === current) next else it })
        sessions.remove(token)
        AiNotificationTools.mailbox.disconnect(current.pairingId)
        return next
    }

    fun nameFor(ctx: Context, token: String): String? = list(ctx).firstOrNull { it.token == token }?.name

    fun isValid(ctx: Context, token: String): Boolean = list(ctx).any { it.token == token }

    /** Called on every authenticated /mcp request; starts that token's session on first sight. */
    @Synchronized fun recordActivity(ctx: Context, token: String, initializeClientInfo: JSONObject? = null) {
        val entry = list(ctx).singleOrNull { it.token == token } ?: return
        AiNotificationTools.observe(AiPairing(entry.pairingId, entry.name))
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
    private val claudeSessions = java.util.concurrent.ConcurrentHashMap<String, String>()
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

    // On-load lock: mark this session id as having received the on-load briefing.
    // Returns true only on the first call; subsequent calls return false (fail-open if id is null).
    fun markOnloadServed(id: String?): Boolean = gate.markOnloadServed(id)

    /** Live sessions this run only, as typed objects for the Settings screen -- see [sessionsJson]
     * for the /health JSON equivalent. Neither ever includes the token value itself. */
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
