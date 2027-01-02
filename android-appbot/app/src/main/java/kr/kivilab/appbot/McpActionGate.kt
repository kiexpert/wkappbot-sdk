package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device ON-LOAD LOCK and INTENT LOCK, enforced per verified MCP session id.
 *
 * claude.ai and ChatGPT clients run no kih hooks, so the phone must refuse by itself:
 *  1. ON-LOAD LOCK: with a mandatory catalog, only skill bootstrap calls run until this
 *     verified session has every required read. Debug/legacy gates keep the first-action briefing.
 *  2. INTENT LOCK: an ACTION call is refused until the session ran a `wkappbot_cli skill search` with
 *     3+ words. The lock re-arms after [INTENT_IDLE_MS] without a skill search.
 *  3. A call with no verified session id is locked for action tools (it can never earn a skill search).
 * Pure Kotlin (no Android types) so it is unit-tested on the JVM.
 */
class McpActionGate(private val clock: () -> Long = System::currentTimeMillis) {
    /** [read]: required skill id -> the list version it was read under (a new list version means the session reads again). */
    private class State {
        @Volatile var lastSkillSearchAtMs: Long? = null; @Volatile var refusals: Int = 0
        val read = ConcurrentHashMap<String, String>()
        /** Every skill this session read, required or not: a comment may name any of them (GhCommentRule). */
        val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Reads that arrived while no list was held (id -> hash, version as the receipt gave them): kept, and counted once the list arrives. */
        val pending = ConcurrentHashMap<String, Pair<String?, String?>>()
    }

    /** The gateway-owned list of skills a session must have read, or null while none was received. */
    @Volatile private var required: RequiredSkills? = null
    /**
     * Opt-in (0 = off, the default): when positive, a required-skill read receipt also counts for its pairing for this long, for fresh MCP sessions of
     * the SAME pairingId and the SAME list version and content hash only. intent-lock stays per session.
     */
    @Volatile var skillsLockPairingTtlMs: Long = 0L
        private set

    private class PairingRead(val version: String, val hash: String?, val atMs: Long)
    /** pairingId -> skill id -> the latest required-skill read recorded for that pairing while the opt-in was on. */
    private val pairingReads = ConcurrentHashMap<String, ConcurrentHashMap<String, PairingRead>>()
    /** Verified MCP session id -> the pairing that owns it; taught only by an authenticated dispatch. */
    private val sessionPairing = ConcurrentHashMap<String, String>()

    /** One skill read: the list version and content hash it was served under, and when. */
    class Receipt(val version: String, val hash: String, val atMs: Long)
    /** What each AI app's own session files on the phone say it read and searched ([SkillReceiptLog]). */
    interface Receipts {
        fun saveRead(session: String, id: String, hash: String, version: String, atMs: Long)
        fun saveSearch(session: String, words: Int, atMs: Long)
        fun read(session: String, id: String, now: Long): Receipt?
        fun searchedAt(session: String, now: Long): Long?
    }
    /** Null (unit tests, a host without files) keeps every lock per session. */
    @Volatile var receipts: Receipts? = null

    /** Turns the opt-in pairing TTL on (milliseconds) or off (0, which also forgets every pairing read). */
    @Synchronized fun setSkillsLockPairingTtl(ms: Long) {
        skillsLockPairingTtlMs = if (ms > 0) ms else 0L
        if (ms <= 0) pairingReads.clear()
    }

    /** Binds a verified session id to its pairing, so receipts for that session can also count for the pairing. */
    @Synchronized fun noteSessionPairing(session: String, pairingId: String) {
        if (session.isEmpty() || pairingId.isEmpty()) return
        if (sessionPairing.size >= MAX_SESSIONS * 4) sessionPairing.clear()
        sessionPairing[session] = pairingId
    }

    /** A pairing ended (token revoked or rotated): its pairing reads and session bindings are gone at once. */
    @Synchronized fun clearPairing(pairingId: String) {
        pairingReads.remove(pairingId)
        sessionPairing.entries.removeIf { it.value == pairingId }
    }

    @Synchronized private fun rememberPairingRead(session: String, id: String, hash: String?, version: String, pending: Boolean = false) {
        if (skillsLockPairingTtlMs <= 0) return
        val pairingId = sessionPairing[session] ?: return
        if (!pairingReads.containsKey(pairingId) && pairingReads.size >= MAX_PAIRINGS) prunePairingReads()
        val reads = pairingReads.getOrPut(pairingId) { ConcurrentHashMap() }
        if (pending && !reads.containsKey(id) && reads.size >= RequiredSkills.MAX_SKILLS) return
        reads[id] = PairingRead(version, hash, clock())
    }

    private fun prunePairingReads() {
        val cutoff = clock() - skillsLockPairingTtlMs
        pairingReads.entries.removeIf { e -> e.value.values.all { it.atMs <= cutoff } }
        if (pairingReads.size >= MAX_PAIRINGS) pairingReads.clear()
    }

    @Synchronized private fun pairingReadValid(pairingId: String?, id: String, r: RequiredSkills, now: Long): Boolean {
        val ttl = skillsLockPairingTtlMs
        if (ttl <= 0 || pairingId == null) return false
        val read = pairingReads[pairingId]?.get(id) ?: return false
        val want = r.skills[id] ?: return false
        if (read.version != r.version) return false
        if (read.hash != null && read.hash != want) return false
        val age = now - read.atMs
        return age >= 0 && age < ttl
    }
    /** Release builds fail closed for every non-bootstrap tool until their required list is satisfied. */
    @Volatile var listRequired = false
    /** Why the list was not received (the last fetch failure), for the refusal text; cleared when a list arrives. */
    @Volatile private var notReceivedReason: String? = null
    /** Asked to fetch the list again; called each time a call is refused for want of it ("retrying on next call"). */
    @Volatile var onListMissing: (() -> Unit)? = null
    fun setRequired(list: RequiredSkills?) { required = list; if (list != null) notReceivedReason = null }
    fun setNotReceived(reason: String) { if (required == null) notReceivedReason = reason }
    fun requiredVersion(): String? = required?.version

    /**
     * A required skill was read in [session]: through the phone's own wkappbot_cli (no [hash]/[version]: the phone served it) or through the gateway
     * (a receipt with the list version and the content hash it served). Counts only for the current list version and, when given, the list's own hash.
     */
    @Synchronized fun recordRead(session: String, id: String, hash: String?, version: String?): Boolean {
        if (id.matches(SKILL_ID)) state(session).seen.add(id.lowercase())
        val r = required
        if (r == null) { // no list yet: keep what arrived, it counts the moment the list does
            if (!id.matches(SKILL_ID)) return false
            state(session).pending[id] = hash to version
            // A complete gateway receipt already has its list identity and content hash.
            // Remember it for the opt-in pairing at arrival, not later settlement: only the
            // exact future list can admit it, with the original TTL and current revocation.
            if (!hash.isNullOrEmpty() && !version.isNullOrEmpty()) {
                rememberPairingRead(session, id, hash, version, pending = true)
                receipts?.saveRead(session, id, hash, version, clock())
            }
            return true
        }
        val want = r.skills[id] ?: return false
        if (!version.isNullOrEmpty() && version != r.version) return false
        if (!hash.isNullOrEmpty() && hash != want) return false
        state(session).read[id] = r.version
        rememberPairingRead(session, id, hash, r.version)
        receipts?.saveRead(session, id, want, r.version, clock())
        return true
    }

    /** Why [recordRead] refused this read, as a fixed category word (only meaningful after it returned false). */
    fun readRejection(id: String, hash: String?, version: String?): String {
        val r = required ?: return "bad_frame" // without a list any well-formed id is kept, so only the id can be at fault
        val want = r.skills[id] ?: return "skill_not_required"
        return if (!version.isNullOrEmpty() && version != r.version) "version_mismatch"
            else if (!hash.isNullOrEmpty() && hash != want) "hash_mismatch" else "bad_frame"
    }

    /** A skill search of [words] words answered by the gateway counts as the intent statement, as when the phone answers it. */
    fun recordSearch(session: String, words: Int): Boolean {
        if (words < MIN_SEARCH_WORDS) return false
        val now = clock()
        state(session).lastSkillSearchAtMs = now
        receipts?.saveSearch(session, words, now)
        return true
    }

    /** The read that clears the skills lock is done: every required skill, or (where no list is required) on-load itself. */
    fun onloadRead(session: String): Boolean {
        val st = states[session] ?: return false
        val r = required ?: return !listRequired && "on-load" in st.seen
        settle(st, r)
        return r.skills.isNotEmpty() && r.skills.keys.all { st.read[it] == r.version }
    }

    /**
     * The skills lock is satisfied for [session] by any evidence [missingRequiredSkills] accepts: its own read, the opt-in
     * pairing receipt, or the sealed receipt in the AI app's session file. Such a session (a per-session-call app that
     * passed by file receipt) is NOT demanded to make the subscribe call — [onloadRead] alone keeps demanding it, as
     * before — but when it calls `ai_recv` itself the subscribe call and its follow/wake-target registration are
     * credited ([McpActionGate.check] and McpDispatcher's subscribe line).
     */
    @Synchronized fun readSatisfied(session: String): Boolean {
        val r = required ?: return onloadRead(session)
        return r.skills.isNotEmpty() && missingRequiredSkills(session, r).isEmpty()
    }

    private val onloadServed = ConcurrentHashMap.newKeySet<String>()
    private val subscribedSessions = ConcurrentHashMap.newKeySet<String>()

    /** True once this session made its subscribe call ([isSubscribe]); one is enough for the whole session. */
    fun subscribed(session: String): Boolean = session in subscribedSessions
    fun markSubscribed(session: String) { subscribedSessions.add(session) }
    /** Sessions refused for the subscribe step, by caller: that caller's next subscribe call counts for them under any session id. */
    private val owedByCaller = ConcurrentHashMap<String, MutableSet<String>>()

    private fun creditSubscribe(caller: String) { owedByCaller.remove(caller)?.forEach(::markSubscribed) }
    private val states = ConcurrentHashMap<String, State>()
    @Volatile private var unverifiedRefusals = 0

    /** Returns true only on the first call per session id (false for a null id: no briefing without a session). */
    fun markOnloadServed(id: String?): Boolean = if (id != null) onloadServed.add(id) else false

    /** Refusals recorded for this session (null id = calls that carried no verified session). */
    fun refusalCount(id: String?): Int = if (id == null) unverifiedRefusals else states[id]?.refusals ?: 0

    sealed class Decision {
        object Allow : Decision()
        class Refuse(val lock: String, val text: String) : Decision()
    }

    /** Decide one tools/call. [args] are the raw tool arguments (wkappbot_cli: `args` string or argv array). */
    fun check(session: String?, tool: String, args: JSONObject, phoneNotices: Boolean = false, caller: String? = null): Decision {
        val argv = if (tool == "wkappbot_cli") argvOf(args.opt("args")) else emptyList()
        // The client's session id may differ between calls: the subscribe call also settles what this caller was refused.
        if (phoneNotices && caller != null && isSubscribe(tool, argv)) creditSubscribe(caller)
        val decision = locks(session, tool, args)
        // The subscribe step is owed only once every other lock is satisfied, so no tool skips a lock and none points back at another.
        if (decision !is Decision.Allow || !phoneNotices || session == null || subscribed(session)) return decision
        val ownRead = onloadRead(session)
        // A session that passed the skills lock by a pairing or file receipt is never refused for the subscribe call; when
        // it calls ai_recv itself that call is credited (markSubscribed + NoticeFollow.follow(detect = true)).
        if (!ownRead && !readSatisfied(session)) return decision
        if (isSubscribe(tool, argv)) { markSubscribed(session); return decision }
        if (!ownRead) return decision
        if (opensBeforeSubscribe(tool, argv)) return decision
        if (caller != null && owedByCaller.size < MAX_SESSIONS) owedByCaller.getOrPut(caller) { ConcurrentHashMap.newKeySet() }.add(session)
        return refuse(session, "subscribe", SUBSCRIBE_TEXT)
    }

    private fun locks(session: String?, tool: String, args: JSONObject): Decision {
        val argv = if (tool == "wkappbot_cli") argvOf(args.opt("args")) else emptyList()
        val skillSearchWords = skillSearchWords(argv)
        if (skillSearchWords != null) {
            // A skill search is read-only; 3+ words proves the session stated what the owner asked for.
            if (!listRequired && session != null && skillSearchWords >= MIN_SEARCH_WORDS) state(session).lastSkillSearchAtMs = clock()
            return Decision.Allow
        }
        if (isBootstrap(tool, argv) || (!listRequired && isReadOnly(tool, argv))) return Decision.Allow
        if (session == null) return refuse(null, "no-session", NO_SESSION_TEXT)
        if (!listRequired && markOnloadServed(session)) return refuse(session, "on-load", "$BRIEFING\n\n$REMEDY_ONLOAD")
        val r = required
        if (listRequired && (r == null || r.skills.isEmpty())) {
            onListMissing?.invoke()
            return refuse(session, "skills", notReceivedText(state(session).pending.keys.sorted()))
        }
        if (r != null) {
            val missing = missingRequiredSkills(session, r)
            if (missing.isNotEmpty()) return refuse(session, "skills", skillsText(r.version, missing))
        }
        // A verified complete on-load read is the release startup proof. If a
        // future list omits it, keep the legacy first-action briefing as well.
        if (listRequired && r?.skills?.containsKey("on-load") != true && markOnloadServed(session))
            return refuse(session, "on-load", "$BRIEFING\n\n$REMEDY_ONLOAD")
        val now = clock()
        fun fresh(at: Long?) = at != null && now - at < INTENT_IDLE_MS
        if (!fresh(state(session).lastSkillSearchAtMs) && !fresh(receipts?.searchedAt(session, now))) return refuse(session, "intent", INTENT_TEXT)
        GhCommentRule.body(tool, args, argv)?.let { body ->
            GhCommentRule.refusal(body, state(session).seen)?.let { return refuse(session, "comment-skill", it) }
        }
        GhPrBodyRule.body(tool, args, argv)?.let { body ->
            GhPrBodyRule.refusal(body)?.let { return refuse(session, "pr-body", it) }
        }
        return Decision.Allow
    }

    /** One coherent pairing snapshot per decision; no partial mix across disable/revoke or rebinding. */
    @Synchronized private fun missingRequiredSkills(session: String, r: RequiredSkills): List<String> {
        val st = state(session)
        settle(st, r)
        val pairing = sessionPairing[session]
        val now = clock()
        return r.skills.keys.filter { st.read[it] != r.version && !pairingReadValid(pairing, it, r, now) && !fileReadValid(session, it, r, now) }
    }

    /** The same app read this skill in another of its sessions: same list version, same content, within a day. */
    private fun fileReadValid(session: String, id: String, r: RequiredSkills, now: Long): Boolean {
        val read = receipts?.read(session, id, now) ?: return false
        return read.version == r.version && read.hash == r.skills[id] && now - read.atMs in 0 until PAIRING_TTL_MS
    }

    /** Reads kept while no list was held count now, when they match the list the session is gated on (version and hash as the receipt gave them). */
    private fun settle(st: State, r: RequiredSkills) {
        for ((id, vh) in st.pending.entries.toList()) {
            val want = r.skills[id]
            if (want != null && (vh.second.isNullOrEmpty() || vh.second == r.version) && (vh.first.isNullOrEmpty() || vh.first == want)) st.read[id] = r.version
            st.pending.remove(id)
        }
    }

    private fun skillsText(version: String, missing: List<String>) =
        "This action did NOT run: this session has not read the required skills (list version $version). " +
            "No read and no gateway receipt has arrived for: ${missing.joinToString(", ")}. " +
            "Read each with wkappbot_cli {\"args\":[\"skill\",\"read\",\"${missing.first()}\"],\"budget\":200000} (the phone or the gateway answers it; " +
            "a read cut by the output budget does not count), then retry; the ones already received are kept."

    private fun notReceivedText(kept: List<String>) =
        "This action did NOT run: required skill list not received (${notReceivedReason ?: "not fetched yet"}); retrying on next call. " +
            (if (kept.isEmpty()) "" else "Reads already received in this session are kept (${kept.joinToString(", ")}) and count as soon as the list arrives. ") +
            "Only skill search, read, and list stay open meanwhile."

    private fun refuse(session: String?, lock: String, text: String): Decision.Refuse {
        if (session == null) unverifiedRefusals++ else state(session).refusals++
        return Decision.Refuse(lock, text)
    }

    private fun state(session: String): State {
        if (states.size > MAX_SESSIONS) {
            val cutoff = clock() - 24L * 3_600_000
            states.entries.removeIf { (it.value.lastSkillSearchAtMs ?: 0L) < cutoff && it.key != session }
        }
        return states.getOrPut(session) { State() }
    }

    /** The refusal as an MCP tool result: isError, content[0] = the refusal text. */
    fun refusalResult(r: Decision.Refuse): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "REFUSED[${r.lock}-lock]: ${r.text}")))
        .put("isError", true)

    companion object {
        /** The intent lock re-arms after this long with no 3+ word skill search in the session (owner may tune). */
        const val INTENT_IDLE_MS = 30L * 60_000
        const val MIN_SEARCH_WORDS = 3
        /** Length of the opt-in pairing-wide skills-lock receipt (24 hours). */
        const val PAIRING_TTL_MS = 24L * 60 * 60_000
        private const val MAX_SESSIONS = 1024
        private const val MAX_PAIRINGS = 256
        private val SKILL_ID = Regex("[A-Za-z0-9._-]{1,120}")

        val READ_ONLY_TOOLS = setOf(
            "a11y_tree", "a11y_find", "a11y_snapshot", "a11y_windows", "a11y_window_tree", "a11y_inspect",
            "core_status", "core_check", "task_status", "ai_list", "ai_status", "ai_inbox", "ai_recv", "app_list", "app_settings_get",
            "perm_status", "session_list", "session_read", "session_export", "ime_status", "saf_list", "saf_stat",
        )

        const val BRIEFING = "AppBot on-load briefing (sent once, on the first tools/call of this MCP session). " +
            "1) Read the screen before you act: a11y_tree or a11y_find, then press controls by their printed name, never by guessed coordinates. " +
            "2) Never type into, send from, buy in or delete in another app unless the phone owner asked for exactly that in this session. " +
            "3) One action per call; read the tree again after each action to confirm it landed. " +
            "4) If a control does not resolve, read the tree again and use the printed name; do not widen, move or resize windows. " +
            "5) Report what you did with the evidence you saw (the node text or the tool result), not what you expected. " +
            "6) Messages for you arrive in tool results as an inbox field; reply with ai_send, confirm with ai_ack."
        private const val REMEDY = "call wkappbot_cli with args \"skill search <three or more words of what the phone owner asked>\", " +
            "then read a top skill, then retry."
        private const val REMEDY_ONLOAD = "This action did NOT run. Read the briefing above, then $REMEDY"
        private const val INTENT_TEXT = "This action did NOT run: this session has not stated the phone owner's intent. One move: $REMEDY " +
            "The lock re-arms after 30 minutes without a skill search."
        const val SUBSCRIBE_CALL = "ai_recv {\"timeoutMs\":0}"
        private const val SUBSCRIBE_TEXT = "This action did NOT run: this session has not subscribed to phone notices. " +
            "Make this one call, then retry: $SUBSCRIBE_CALL"
        private val OPEN_BEFORE_SUBSCRIBE = setOf("ai_ack", "ai_status", "ai_list", "ai_inbox", "core_status", "core_check", "task_status",
            "perm_status", "ime_status")

        /** The subscribe call, as the tool or as `ai recv` through wkappbot_cli. */
        fun isSubscribe(tool: String, argv: List<String>): Boolean =
            tool == "ai_recv" || (tool == "wkappbot_cli" && argv.take(2) == listOf("ai", "recv"))

        private fun opensBeforeSubscribe(tool: String, argv: List<String>): Boolean = tool in OPEN_BEFORE_SUBSCRIBE ||
            (tool == "wkappbot_cli" && (gatewayVerb(argv) || argv.firstOrNull() == "dictation" ||
                (argv.firstOrNull() == "ai" && argv.getOrNull(1) in setOf("ack", "status", "list", "inbox"))))

        private const val NO_SESSION_TEXT = "This action did NOT run: the call carries no verified MCP session id (send the Mcp-Session-Id " +
            "issued by initialize), so the on-load and intent locks cannot be satisfied. Re-initialize, then $REMEDY"

        /** `wkappbot_cli` args as argv: an array, or a string split on whitespace. */
        fun argvOf(raw: Any?): List<String> = when (raw) {
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.opt(it) as? String }
            is String -> raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            else -> emptyList()
        }

        /** True for the `wkappbot_cli` verbs the gateway answers itself: `skill ...` and `reflex ...` (the same split as isGatewayVerb in cloudflare-gateway/src/skills.js). */
        fun gatewayVerb(argv: List<String>): Boolean = argv.firstOrNull()?.lowercase() in setOf("skill", "reflex")

        /** Word count of a `skill search ...` command, or null when argv is not a skill search. */
        fun skillSearchWords(argv: List<String>): Int? {
            if (argv.size < 2 || argv[0] != "skill" || argv[1] != "search") return null
            // `--keep FRAGMENT` only picks what is shown: its value is not intent evidence. First as argv items (a quoted value may
            // hold several words), then again word by word, for an item that carries the whole command in one string.
            val words = withoutKeep(withoutKeep(argv.drop(2)).joinToString(" ").trim().split(Regex("\\s+")))
            val query = words.filter { !it.startsWith("--") }.joinToString(" ").trim()
            if (query.isEmpty()) return 0
            if ('=' !in query) return query.split(Regex("\\s+")).count { !it.startsWith("--") }
            val parts = query.split('=')
            val valid = parts.size == 4 && query.none { it.isWhitespace() } &&
                parts.take(3).all { it.isNotEmpty() && "--" !in it && !it.startsWith('-') && !it.endsWith('-') } &&
                Regex("[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2,}").matches(parts[3])
            return if (valid) 4 else 0
        }

        private fun withoutKeep(terms: List<String>): List<String> {
            val rest = ArrayList<String>()
            var i = 0
            while (i < terms.size) {
                val term = terms[i++]
                if (term.equals("--keep", ignoreCase = true) && i < terms.size) i++ else rest.add(term)
            }
            return rest
        }

        /**
         * The skill id of a whole read: `skill read <id>` (or show), bare or with the documented `--if-newer` refresh, which the gateway accepts for a
         * receipt too. A projected read (`--keep`) or any other form returns null and never counts as read.
         */
        fun completeSkillRead(argv: List<String>): String? =
            argv.getOrNull(2)?.takeIf {
                argv[0] == "skill" && argv[1] in setOf("read", "show") && SKILL_ID.matches(it) &&
                    (argv.size == 3 || (argv.size == 4 && argv[3] == "--if-newer"))
            }

        private fun isBootstrap(tool: String, argv: List<String>): Boolean =
            tool == "wkappbot_cli" && argv.size >= 2 && argv[0] == "skill" && argv[1] in setOf("read", "show", "search", "list")

        fun isReadOnly(tool: String, argv: List<String>): Boolean =
            tool in READ_ONLY_TOOLS || isBootstrap(tool, argv)
    }
}
