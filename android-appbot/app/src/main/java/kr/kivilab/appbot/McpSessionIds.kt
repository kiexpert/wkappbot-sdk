package kr.kivilab.appbot

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * MCP session ids of the phone's own /mcp server (same rules as the Worker gateway, services/wksig/src/mcp-session.js, Dot spec wksig#76 7652807976):
 *  - an id is minted by the SERVER, only at an authenticated `initialize`, and bound to the caller's one-way owner key (never the token);
 *  - a request carrying `Mcp-Session-Id` is verified against that owner BEFORE the harness gate, session logging or any tool runs;
 *  - an unknown, malformed, expired or another caller's id all get ONE indistinguishable answer ([NOT_FOUND_BODY], HTTP 404), and a rejected id never falls
 *    back to a fresh or derived session;
 *  - a failure while checking refuses the request ([UNAVAILABLE_BODY], HTTP 503: fail closed);
 *  - a request with NO session header keeps the legacy behaviour, explicitly: it is recorded under the id derived from its token and client name.
 * Ids outlive an app update or restart through [Store], as one-way hashes with their owner and expiry; a client that does not re-initialize on a 404
 * would otherwise lose the phone at every update. A direct local id is not kept: its seat lives in memory, so that client registers again.
 */
class McpSessionIds(private val clock: () -> Long = { System.currentTimeMillis() },
                    private val rng: SecureRandom = SecureRandom(),
                    private val store: Store? = null) {
    /** Private text storage. It never sees an id, only its hash. */
    interface Store { fun load(): String?; fun save(text: String) }

    companion object {
        const val TTL_MS = 24L * 3600_000
        const val MAX_LIVE_PER_OWNER = 32
        const val NOT_FOUND_MESSAGE = "session not found: do not make up a session number; send initialize again and use the Mcp-Session-Id it issues"
        const val NOT_FOUND_BODY = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001,\"message\":\"session not found: do not make up a session number; send initialize again and use the Mcp-Session-Id it issues\"}}"
        const val UNAVAILABLE_BODY = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32002,\"message\":\"session store unavailable\"}}"
        private val SHAPE = Regex("^[0-9a-f]{32}$")
        private val KEPT = Regex("^[0-9a-f]{64}$")
        private val CLIENT = Regex("^[A-Za-z0-9._-]{1,80}$")
        internal fun isIssuedIdShape(id: String) = SHAPE.matches(id)
        private fun hash(id: String) = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
    }

    private class Entry(val owner: String, val expiresAt: Long, val local: Boolean, var client: String? = null)
    /** By the hash of the id, oldest first. */
    private val live = LinkedHashMap<String, Entry>()
    private val perOwner = HashMap<String, ArrayDeque<String>>()

    init {
        // One line per id: hash, expiry, owner and, once its initialize named one, the client. An unreadable line is skipped; unreadable storage means no kept ids, as before.
        runCatching { store?.load() }.getOrNull()?.lineSequence()?.forEach { line ->
            val f = line.split(' ', limit = 4); val expiresAt = f.getOrNull(1)?.toLongOrNull()
            if (f.size >= 3 && KEPT.matches(f[0]) && expiresAt != null && expiresAt > clock() && expiresAt <= clock() + TTL_MS)
                add(f[0], Entry(f[2], expiresAt, false, f.getOrNull(3)?.takeIf { CLIENT.matches(it) }))
        }
    }

    private fun add(key: String, entry: Entry) {
        val q = perOwner.getOrPut(entry.owner) { ArrayDeque() }
        q.addLast(key)
        while (q.size > MAX_LIVE_PER_OWNER) live.remove(q.removeFirst())
        live[key] = entry
    }

    private fun keep() {
        val target = store ?: return
        val rows = live.entries.filter { !it.value.local && it.value.expiresAt > clock() }
        runCatching { target.save(rows.joinToString("\n") { "${it.key} ${it.value.expiresAt} ${it.value.owner}" + (it.value.client?.let { c -> " $c" } ?: "") }) }
    }

    /** Mints a fresh id for [owner] (the caller's owner key); the oldest live ids beyond the cap are dropped. */
    @Synchronized fun open(owner: String, local: Boolean = false): String {
        val bytes = ByteArray(16).also { rng.nextBytes(it) }
        val id = bytes.joinToString("") { "%02x".format(it) }
        add(hash(id), Entry(owner, clock() + TTL_MS, local))
        if (!local) keep()
        return id
    }

    /** Names the client of a session, once: what its `initialize` said stays for as long as the number lives, restarts included. */
    @Synchronized fun bindClient(id: String, client: String) {
        val e = if (isIssuedIdShape(id)) live[hash(id)] else null
        if (e == null || e.client != null || !CLIENT.matches(client)) return
        e.client = client
        if (!e.local) keep()
    }
    @Synchronized fun clientOf(id: String): String? = if (isIssuedIdShape(id)) live[hash(id)]?.client else null

    /** True only for a live id minted for exactly this owner. */
    @Synchronized fun check(owner: String, id: String): Boolean {
        if (!isIssuedIdShape(id)) return false
        val e = live[hash(id)] ?: return false
        return e.owner == owner && e.expiresAt > clock()
    }
    /** Why [check] says no, as a fixed category word; null when the id is live and this owner's. */
    @Synchronized fun rejection(owner: String, id: String): String? {
        val e = if (isIssuedIdShape(id)) live[hash(id)] else null
        return when {
            e == null -> "session_unknown" // never issued here, evicted, or a direct local one from before the app restarted
            e.owner != owner -> "session_other_owner" // issued to another bearer, e.g. before a token refresh
            e.expiresAt <= clock() -> "session_expired"
            else -> null
        }
    }
    @Synchronized fun isLocal(owner: String, id: String): Boolean =
        check(owner, id) && live[hash(id)]?.local == true

}
