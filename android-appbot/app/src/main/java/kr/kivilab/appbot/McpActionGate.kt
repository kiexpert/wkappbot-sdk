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
 *  4. HOST CONVERSATION: some hosts open a new MCP session for every call. A read or search made in a verified session is therefore also kept, for
 *     [CONVERSATION_TTL_MS], under the caller's owner key plus the host's conversation id ([GateReceipts.conversationKey]) and counts for another
 *     VERIFIED session of that same pair. It proves reading and stating intent only: never a login, a consent or any other permission.
 * Pure Kotlin (no Android types) so it is unit-tested on the JVM.
 */
class McpActionGate(private val clock: () -> Long = System::currentTimeMillis) {
    /** [read]: required skill id -> the list version it was read under (a new list version means the session reads again). */
    private class State {
        @Volatile var lastSkillSearchAtMs: Long? = null; @Volatile var refusals: Int = 0
        val read = ConcurrentHashMap<String, String>()
        /** Reads that arrived while no list was held (id -> hash, version as the receipt gave them): kept, and counted once the list arrives. */
        val pending = ConcurrentHashMap<String, Pair<String?, String?>>()
    }

    /** What one (owner, host conversation) read and searched; [atMs] is never refreshed by use, so each proof ends on its own. */
    private class Proof(val hash: String?, val version: String?, val atMs: Long)
    private class Conversation { val reads = ConcurrentHashMap<String, Proof>(); @Volatile var searchAtMs: Long? = null; @Volatile var touchedAtMs: Long = 0 }
    private val conversations = ConcurrentHashMap<String, Conversation>()

    /** The gateway-owned list of skills a session must have read, or null while none was received. */
    @Volatile private var required: RequiredSkills? = null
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
    fun recordRead(session: String, id: String, hash: String?, version: String?, conversation: String? = null): Boolean {
        val r = required
        if (r == null) { // no list yet: keep what arrived, it counts the moment the list does
            if (!id.matches(SKILL_ID)) return false
            state(session).pending[id] = hash to version
            conversation?.let { conversation(it).reads[id] = Proof(hash, version, clock()) }
            return true
        }
        val want = r.skills[id] ?: return false
        if (!version.isNullOrEmpty() && version != r.version) return false
        if (!hash.isNullOrEmpty() && hash != want) return false
        state(session).read[id] = r.version
        conversation?.let { conversation(it).reads[id] = Proof(want, r.version, clock()) }
        return true
    }

    private fun conversationRead(key: String?, id: String, r: RequiredSkills): Boolean {
        val p = key?.let { conversations[it]?.reads?.get(id) } ?: return false
        return clock() - p.atMs < CONVERSATION_TTL_MS && (p.version.isNullOrEmpty() || p.version == r.version) &&
            (p.hash.isNullOrEmpty() || p.hash == r.skills[id])
    }

    private fun conversationSearchAt(key: String?): Long? =
        key?.let { conversations[it]?.searchAtMs }?.takeIf { clock() - it < CONVERSATION_TTL_MS }

    private fun conversation(key: String): Conversation {
        val now = clock()
        if (conversations.size >= MAX_CONVERSATIONS && !conversations.containsKey(key)) {
            conversations.entries.removeIf { now - it.value.touchedAtMs >= CONVERSATION_TTL_MS }
            while (conversations.size >= MAX_CONVERSATIONS)
                conversations.remove(conversations.entries.minByOrNull { it.value.touchedAtMs }?.key ?: break)
        }
        return conversations.getOrPut(key) { Conversation() }.also { it.touchedAtMs = now }
    }

    /** Why [recordRead] refused this read, as a fixed category word (only meaningful after it returned false). */
    fun readRejection(id: String, hash: String?, version: String?): String {
        val r = required ?: return "bad_frame" // without a list any well-formed id is kept, so only the id can be at fault
        val want = r.skills[id] ?: return "skill_not_required"
        return if (!version.isNullOrEmpty() && version != r.version) "version_mismatch"
            else if (!hash.isNullOrEmpty() && hash != want) "hash_mismatch" else "bad_frame"
    }

    /** A skill search of [words] words answered by the gateway counts as the intent statement, as when the phone answers it. */
    fun recordSearch(session: String, words: Int, conversation: String? = null): Boolean {
        if (words < MIN_SEARCH_WORDS) return false
        state(session).lastSkillSearchAtMs = clock()
        conversation?.let { conversation(it).searchAtMs = clock() }
        return true
    }

    private val onloadServed = ConcurrentHashMap.newKeySet<String>()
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
    fun check(session: String?, tool: String, args: JSONObject, conversation: String? = null): Decision {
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
            val st = state(session)
            settle(st, r)
            val missing = r.skills.keys.filter { st.read[it] != r.version && !conversationRead(conversation, it, r) }
            if (missing.isNotEmpty()) return refuse(session, "skills", skillsText(r.version, missing))
        }
        // A verified complete on-load read is the release startup proof. If a
        // future list omits it, keep the legacy first-action briefing as well.
        if (listRequired && r?.skills?.containsKey("on-load") != true && markOnloadServed(session))
            return refuse(session, "on-load", "$BRIEFING\n\n$REMEDY_ONLOAD")
        val last = listOfNotNull(state(session).lastSkillSearchAtMs, conversationSearchAt(conversation)).maxOrNull()
        if (last == null || clock() - last >= INTENT_IDLE_MS) return refuse(session, "intent", INTENT_TEXT)
        return Decision.Allow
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
            "Read each with wkappbot_cli args \"skill read <id>\" (the phone or the gateway answers it), then retry; the ones already received are kept."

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
        private const val MAX_SESSIONS = 1024
        /** How long a read or search stays usable from another session of the same owner and host conversation. */
        const val CONVERSATION_TTL_MS = 30L * 60_000
        private const val MAX_CONVERSATIONS = 256
        private val SKILL_ID = Regex("[A-Za-z0-9._-]{1,120}")

        val READ_ONLY_TOOLS = setOf(
            "a11y_tree", "a11y_find", "a11y_snapshot", "a11y_windows", "a11y_window_tree", "a11y_inspect",
            "core_status", "core_check", "task_status", "ai_list", "ai_status", "ai_recv", "app_list", "app_settings_get",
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
        private const val NO_SESSION_TEXT = "This action did NOT run: the call carries no verified MCP session id (send the Mcp-Session-Id " +
            "issued by initialize), so the on-load and intent locks cannot be satisfied. Re-initialize, then $REMEDY"

        /** `wkappbot_cli` args as argv: an array, or a string split on whitespace. */
        fun argvOf(raw: Any?): List<String> = when (raw) {
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.opt(it) as? String }
            is String -> raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            else -> emptyList()
        }

        /** Word count of a `skill search ...` command, or null when argv is not a skill search. */
        fun skillSearchWords(argv: List<String>): Int? {
            if (argv.size < 2 || argv[0] != "skill" || argv[1] != "search") return null
            val query = argv.drop(2).filterNot { it.startsWith("--") }.joinToString(" ").trim()
            if (query.isEmpty()) return 0
            if ('=' !in query) return query.split(Regex("\\s+")).size
            val parts = query.split('=')
            val valid = parts.size == 4 && query.none { it.isWhitespace() } &&
                parts.take(3).all { it.isNotEmpty() && "--" !in it && !it.startsWith('-') && !it.endsWith('-') } &&
                Regex("[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2,}").matches(parts[3])
            return if (valid) 4 else 0
        }

        fun completeSkillRead(argv: List<String>): String? =
            argv.getOrNull(2)?.takeIf { argv.size == 3 && argv[0] == "skill" && argv[1] in setOf("read", "show") && SKILL_ID.matches(it) }

        private fun isBootstrap(tool: String, argv: List<String>): Boolean =
            tool == "wkappbot_cli" && argv.size >= 2 && argv[0] == "skill" && argv[1] in setOf("read", "show", "search", "list")

        fun isReadOnly(tool: String, argv: List<String>): Boolean =
            tool in READ_ONLY_TOOLS || isBootstrap(tool, argv)
    }
}
