package kr.kivilab.appbot

import org.json.JSONObject

/**
 * The skill reads and searches of each AI app, kept in that app's own session files on the phone (owner 2027-01-01: the locks look at
 * the device session file of each AI app, and a read missing from it is a bug).
 *
 * The gateway answers `skill read` and `skill search` itself, so those calls never reached a session file, and a client that opens a new MCP
 * session for every call could never satisfy a lock kept per session. Each accepted read or search is now one row of its session's file:
 *   {"type":"system","subtype":"skill_receipt","kind":"read","skill":"on-load","hash":"<sha256>","listVersion":"<v>","atMs":<ms>,"seal":"<hmac>"}
 *   {"type":"system","subtype":"skill_receipt","kind":"search","words":<n>,"atMs":<ms>,"seal":"<hmac>"}
 * and [McpActionGate] looks here when its own session has none. Only files of the same token owner AND the same client count; a session that named
 * no client, a direct local one and a sector ([isSector], a fresh agent that must read for itself) neither write nor use them.
 * The record folder also holds files this phone did not write (`session_pull`), so a row counts only with a [seal] made here over its token owner,
 * client and content; the key never leaves the Android keystore. With no seal (no key) nothing is saved and every lock stays per session.
 * The files are read once per app; after that the newest receipts are held in memory until the owner deletes the records.
 */
class SkillReceiptLog(private val sessions: McpSessionIds, private val clients: ClientRegistry, private val log: () -> SessionLog,
                      private val seal: (String) -> String?, private val isSector: (String) -> Boolean = { false }) : McpActionGate.Receipts {
    private class App(val clears: Int) { val reads = HashMap<String, McpActionGate.Receipt>(); var searchedAt: Long? = null }
    private val apps = HashMap<String, App>()

    private fun caller(session: String): Caller? {
        if (isSector(session)) return null
        val (owner, client) = sessions.seatOf(session) ?: return null
        if (client == CallerScope.UNKNOWN) return null
        val info = clients.clientInfoForSession(session)
        return Caller(info?.optString("name")?.ifEmpty { null } ?: client, info?.optString("version")?.ifEmpty { null }, ownerKey = owner, client = client)
    }

    private fun app(c: Caller, now: Long): App {
        val key = c.ownerKey + "/" + c.folder
        val clears = log().clears
        apps[key]?.takeIf { it.clears == clears }?.let { return it }
        val fresh = App(clears)
        // the newest sealed row of each skill, and of the searches, is all the locks ask for
        log().receiptRows(c.ownerKey!!, c.folder, now - McpActionGate.PAIRING_TTL_MS).groupBy { it.optString("kind") + " " + it.optString("skill") }
            .values.forEach { rows -> rows.sortedByDescending { it.optLong("atMs") }.firstOrNull { sealed(c, it) }?.let { take(fresh, it) } }
        apps[key] = fresh
        return fresh
    }

    private fun sealOf(c: Caller, row: JSONObject): String? =
        seal("skill_receipt\n" + Canonical.json(org.json.JSONArray(listOf(c.ownerKey, c.folder) + SEALED.map { row.opt(it)?.toString() ?: "" })))
    private fun sealed(c: Caller, row: JSONObject): Boolean = row.optString("seal").let { it.isNotEmpty() && it == sealOf(c, row) }

    private fun take(app: App, row: JSONObject) {
        val at = row.optLong("atMs", 0)
        if (at <= 0) return
        when (row.optString("kind")) {
            "read" -> {
                val id = row.optString("skill"); val hash = row.optString("hash"); val version = row.optString("listVersion")
                if (id.isNotEmpty() && hash.isNotEmpty() && version.isNotEmpty() && (app.reads[id]?.atMs ?: 0) <= at)
                    app.reads[id] = McpActionGate.Receipt(version, hash, at)
            }
            "search" -> if (row.optInt("words") >= McpActionGate.MIN_SEARCH_WORDS && (app.searchedAt ?: 0) <= at) app.searchedAt = at
        }
    }

    /** A failed write changes no verdict of the calling session; the row is then missing for the other sessions, which ask for the read again. */
    @Synchronized private fun save(session: String, atMs: Long, row: JSONObject) {
        runCatching {
            val c = caller(session) ?: return
            row.put("atMs", atMs).put("seal", sealOf(c, row) ?: return)
            val held = app(c, atMs)
            log().recordSkillReceipt(c, session, row)
            take(held, row)
        }
    }

    override fun saveRead(session: String, id: String, hash: String, version: String, atMs: Long) =
        save(session, atMs, JSONObject().put("kind", "read").put("skill", id).put("hash", hash).put("listVersion", version))

    override fun saveSearch(session: String, words: Int, atMs: Long) = save(session, atMs, JSONObject().put("kind", "search").put("words", words))

    @Synchronized override fun read(session: String, id: String, now: Long): McpActionGate.Receipt? =
        runCatching { caller(session)?.let { app(it, now).reads[id] } }.getOrNull()

    @Synchronized override fun searchedAt(session: String, now: Long): Long? =
        runCatching { caller(session)?.let { app(it, now).searchedAt } }.getOrNull()

    private companion object { val SEALED = listOf("kind", "skill", "hash", "listVersion", "words", "atMs") }
}
