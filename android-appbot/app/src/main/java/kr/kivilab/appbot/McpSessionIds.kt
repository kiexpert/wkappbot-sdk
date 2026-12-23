package kr.kivilab.appbot

import java.security.SecureRandom

/**
 * MCP session ids of the phone's own /mcp server (same rules as the Worker gateway, services/wksig/src/mcp-session.js, Dot spec wksig#76 7652807976):
 *  - an id is minted by the SERVER, only at an authenticated `initialize`, and bound to the caller's one-way owner key (never the token);
 *  - a request carrying `Mcp-Session-Id` is verified against that owner BEFORE the harness gate, session logging or any tool runs;
 *  - an unknown, malformed, expired or another caller's id all get ONE indistinguishable answer ([NOT_FOUND_BODY], HTTP 404), and a rejected id never falls
 *    back to a fresh or derived session;
 *  - a failure while checking refuses the request ([UNAVAILABLE_BODY], HTTP 503: fail closed);
 *  - a request with NO session header keeps the legacy behaviour, explicitly: it is recorded under the id derived from its token and client name.
 * Ids live in memory: after an app restart every old id is unknown and the client re-initializes (the standard MCP recovery for a 404).
 */
class McpSessionIds(private val clock: () -> Long = { System.currentTimeMillis() },
                    private val rng: SecureRandom = SecureRandom()) {
    companion object {
        const val TTL_MS = 24L * 3600_000
        const val MAX_LIVE_PER_OWNER = 32
        const val NOT_FOUND_BODY = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001,\"message\":\"session not found\"}}"
        const val UNAVAILABLE_BODY = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32002,\"message\":\"session store unavailable\"}}"
        private val SHAPE = Regex("^[0-9a-f]{32}$")
        internal fun isIssuedIdShape(id: String) = SHAPE.matches(id)
    }

    private class Entry(val owner: String, val expiresAt: Long, val local: Boolean, val oauth: Boolean)
    private val live = HashMap<String, Entry>()
    private val perOwner = HashMap<String, ArrayDeque<String>>()

    /** Mints a fresh id for [owner] (the caller's owner key); the oldest live ids beyond the cap are dropped. */
    @Synchronized fun open(owner: String, local: Boolean = false, oauth: Boolean = false): String {
        val bytes = ByteArray(16).also { rng.nextBytes(it) }
        val id = bytes.joinToString("") { "%02x".format(it) }
        val q = perOwner.getOrPut(owner) { ArrayDeque() }
        q.addLast(id)
        while (q.size > MAX_LIVE_PER_OWNER) live.remove(q.removeFirst())
        live[id] = Entry(owner, clock() + TTL_MS, local, oauth)
        return id
    }

    /** True only for a live id minted for exactly this owner. */
    @Synchronized fun check(owner: String, id: String): Boolean {
        if (!isIssuedIdShape(id)) return false
        val e = live[id] ?: return false
        return e.owner == owner && e.expiresAt > clock()
    }
    /** Why [check] says no, as a fixed category word; null when the id is live and this owner's. */
    @Synchronized fun rejection(owner: String, id: String): String? {
        val e = if (isIssuedIdShape(id)) live[id] else null
        return when {
            e == null -> "session_unknown" // never issued here, evicted, or issued before the app restarted
            e.owner != owner -> "session_other_owner" // issued to another bearer, e.g. before a token refresh
            e.expiresAt <= clock() -> "session_expired"
            else -> null
        }
    }
    /** True only for a live session of this owner that was opened with a verified OAuth grant through the Worker. */
    @Synchronized fun isOAuth(owner: String, id: String): Boolean =
        live[id]?.oauth == true && check(owner, id)
    @Synchronized fun isLocal(owner: String, id: String): Boolean =
        live[id]?.local == true && check(owner, id)

}
