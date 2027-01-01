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
 *  - a request with NO session header is nobody's in particular: it is recorded as client "unknown" and reads only that one scope ([CallerScope]).
 *  - the live cap counts per owner AND client, so one app opening sessions does not push out another's; the least recently used goes first.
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
        const val MAX_LIVE_PER_CLIENT = 32
        const val MAX_LIVE_PER_OWNER = 128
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

    private class Entry(val owner: String, val expiresAt: Long, val local: Boolean, var client: String? = null, val generation: Long)
    /** By the hash of the id, least recently used first. */
    private val live = LinkedHashMap<String, Entry>()
    /**
     * Connection generation counter, tied to session number issuance: every [open] gets the next
     * value, so a reconnect's new number is always newer than an older one. It is never reset or
     * cleared by a size cap -- a number that left [live] (evicted, expired) simply has no generation.
     */
    private var generationCounter = 0L

    init {
        // One line per id: hash, expiry, owner, client ("-" when none) and the issued generation.
        // An unreadable line is skipped; unreadable storage means no kept ids, as before. A legacy line
        // without the generation field (old three/four-field format) is restored with generation 0:
        // it is kept as a live session number, but its owner-notice address is never promoted (fail-closed)
        // until the client reconnects with a fresh number that carries a real generation.
        runCatching { store?.load() }.getOrNull()?.lineSequence()?.forEach { line ->
            val f = line.split(' ', limit = 5); val expiresAt = f.getOrNull(1)?.toLongOrNull()
            if (f.size >= 3 && KEPT.matches(f[0]) && expiresAt != null && expiresAt > clock() && expiresAt <= clock() + TTL_MS) {
                val client = f.getOrNull(3)?.takeIf { it != "-" && CLIENT.matches(it) }
                val gen = f.getOrNull(4)?.toLongOrNull()?.takeIf { it > 0L } ?: 0L
                add(f[0], Entry(f[2], expiresAt, false, client, generation = gen))
                if (gen > generationCounter) generationCounter = gen
            }
        }
    }

    private fun nextGeneration(): Long = ++generationCounter

    private fun add(key: String, entry: Entry) {
        live[key] = entry
        trim(entry.owner, entry.client)
    }

    /** At most [MAX_LIVE_PER_CLIENT] for this client; beyond the owner's total, the client holding the most gives one up. */
    private fun trim(owner: String, client: String?) {
        fun held() = live.entries.filter { it.value.owner == owner }
        held().filter { it.value.client == client }.map { it.key }.dropLast(MAX_LIVE_PER_CLIENT).forEach { live.remove(it) }
        while (held().size > MAX_LIVE_PER_OWNER)
            live.remove(held().groupBy { it.value.client }.values.maxByOrNull { it.size }!!.first().key)
    }

    private fun used(key: String, entry: Entry) { live.remove(key); live[key] = entry }

    private fun keep() {
        val target = store ?: return
        val rows = live.entries.filter { !it.value.local && it.value.expiresAt > clock() }
        // The issued generation is persisted as its own column: LRU order alone would hand a late-used
        // older number a newer generation after a restart (A issued, B reconnects, A called, save/load).
        runCatching { target.save(rows.joinToString("\n") { "${it.key} ${it.value.expiresAt} ${it.value.owner} ${it.value.client ?: "-"} ${it.value.generation}" }) }
    }

    /** Mints a fresh id for [owner] (the caller's owner key); the least recently used ids beyond the cap are dropped. */
    @Synchronized fun open(owner: String, local: Boolean = false): String {
        val bytes = ByteArray(16).also { rng.nextBytes(it) }
        val id = bytes.joinToString("") { "%02x".format(it) }
        add(hash(id), Entry(owner, clock() + TTL_MS, local, generation = nextGeneration()))
        if (!local) keep()
        return id
    }

    /** Names the client of a session, once: what its `initialize` said stays for as long as the number lives, restarts included. */
    @Synchronized fun bindClient(id: String, client: String) {
        val e = if (isIssuedIdShape(id)) live[hash(id)] else null
        if (e == null || e.client != null || !CLIENT.matches(client)) return
        e.client = client
        used(hash(id), e)
        trim(e.owner, client)
        if (!e.local) keep()
    }
    @Synchronized fun clientOf(id: String): String? = if (isIssuedIdShape(id)) live[hash(id)]?.client else null

    /**
     * The connection generation of a live session number: assigned when the number was issued and
     * monotonic across reconnects. Null for an unknown, evicted or expired number (expired entries
     * are dropped here): callers must treat null as no verified connection and never let it write
     * an owner-notice address. There is no size cap or reset that could hand an old number a new
     * generation.
     */
    @Synchronized fun generationOf(id: String): Long? {
        if (!isIssuedIdShape(id)) return null
        val key = hash(id)
        val e = live[key] ?: return null
        if (e.expiresAt <= clock()) { live.remove(key); return null }
        return e.generation
    }

    /** The owner key and the named client of a live id; null for a direct local one or one that named no client. */
    @Synchronized fun seatOf(id: String): Pair<String, String>? {
        val e = (if (isIssuedIdShape(id)) live[hash(id)] else null) ?: return null
        return e.client?.takeIf { !e.local && e.expiresAt > clock() }?.let { e.owner to it }
    }

    /** True only for a live id minted for exactly this owner. */
    @Synchronized fun check(owner: String, id: String): Boolean {
        if (!isIssuedIdShape(id)) return false
        val key = hash(id)
        val e = live[key] ?: return false
        if (e.owner != owner || e.expiresAt <= clock()) return false
        used(key, e)
        return true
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
