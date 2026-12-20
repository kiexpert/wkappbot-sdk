package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device ON-LOAD LOCK and INTENT LOCK, enforced per verified MCP session id.
 *
 * claude.ai and ChatGPT clients run no kih hooks, so the phone must refuse by itself:
 *  1. ON-LOAD LOCK: the first ACTION call of a session (before the briefing was served) is refused with the
 *     briefing text; the action does not run. Read-only calls still run and carry the briefing as before.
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
        /** Reads that arrived while no list was held (id -> hash, version as the receipt gave them): kept, and counted once the list arrives. */
        val pending = ConcurrentHashMap<String, Pair<String?, String?>>()
    }

    /** The gateway-owned list of skills a session must have read, or null while none was received. */
    @Volatile private var required: RequiredSkills? = null
    /** True where a list is mandatory (the phone's release builds): with none received every non-read-only call is refused, never let through on the briefing and intent locks alone. */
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
    fun recordRead(session: String, id: String, hash: String?, version: String?): Boolean {
        val r = required
        if (r == null) { // no list yet: keep what arrived, it counts the moment the list does
            if (!id.matches(SKILL_ID)) return false
            state(session).pending[id] = hash to version
            return true
        }
        val want = r.skills[id] ?: return false
        if (!version.isNullOrEmpty() && version != r.version) return false
        if (!hash.isNullOrEmpty() && hash != want) return false
        state(session).read[id] = r.version
        return true
    }

    /** A skill search of [words] words answered by the gateway counts as the intent statement, as when the phone answers it. */
    fun recordSearch(session: String, words: Int): Boolean {
        if (words < MIN_SEARCH_WORDS) return false
        state(session).lastSkillSearchAtMs = clock()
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
    fun check(session: String?, tool: String, args: JSONObject): Decision {
        val argv = if (tool == "wkappbot_cli") argvOf(args.opt("args")) else emptyList()
        val skillSearchWords = skillSearchWords(argv)
        if (skillSearchWords != null) {
            // A skill search is read-only; 3+ words proves the session stated what the owner asked for.
            if (session != null && skillSearchWords >= MIN_SEARCH_WORDS) state(session).lastSkillSearchAtMs = clock()
            return Decision.Allow
        }
        if (isReadOnly(tool, argv)) return Decision.Allow
        if (session == null) return refuse(null, "no-session", NO_SESSION_TEXT)
        if (markOnloadServed(session)) return refuse(session, "on-load", "$BRIEFING\n\n$REMEDY_ONLOAD")
        val r = required
        if (r == null && listRequired) {
            onListMissing?.invoke()
            return refuse(session, "skills", notReceivedText(state(session).pending.keys.sorted()))
        }
        if (r != null) {
            val st = state(session)
            settle(st, r)
            val missing = r.skills.keys.filter { st.read[it] != r.version }
            if (missing.isNotEmpty()) return refuse(session, "skills", skillsText(r.version, missing))
        }
        val last = state(session).lastSkillSearchAtMs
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
            "Read-only tools stay open meanwhile."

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
            val query = ArrayList<String>()
            var i = 2
            while (i < argv.size) {
                val term = argv[i++]
                if (term.equals("--keep", ignoreCase = true) && i < argv.size) i++
                else query.add(term)
            }
            val terms = query.flatMap { it.split(QUERY_SPACE) }
                .filter { it.isNotEmpty() && !it.startsWith("--") }
            val assigned = terms.filter { '=' in it }
            val canonical = assigned.any { term -> term.count { it == '=' } >= 2 } ||
                (assigned.size >= 2 && assigned.any { !ORDINARY_ASSIGNMENT.matches(it) })
            if (!canonical) return terms.size
            val token = terms.singleOrNull()?.takeIf { it.length <= 4096 } ?: return 0
            val chains = token.split('=')
            if (chains.size != 4) return 0
            val parts = chains.map { it.split('-') }
            if (parts.withIndex().any { (i, chain) ->
                val valid = if (i == 3) ENGLISH_KEYWORD else INTENT_PART
                chain.any { !valid.matches(it) }
            } || chains.take(3).any { !LETTER.containsMatchIn(it) }) return 0
            val meaning = chains.take(3).map { chain -> INTENT_TERM.findAll(
                Normalizer.normalize(chain, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            ).joinToString("-") { it.value } }
            if (meaning.distinct().size != 3) return 0
            return parts[0].asSequence().flatMap { part ->
                val normalized = Normalizer.normalize(part, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
                INTENT_TERM.findAll(normalized).map { it.value }
            }.filter { word ->
                word.codePointCount(0, word.length) >= 2 && LETTER.containsMatchIn(word) &&
                    !ONLY_JAMO.matches(word) && word !in INTENT_FILLER
            }.distinct().take(64).count()
        }

        // Keep canonical full-chain validation in sync with the gateway parser in skills.js.
        private val INTENT_FILLER = ("a an the and or of to for in on it is are i me my you your uh um well okay ok " +
            "그냥 근데 그러니까 음 어 아 그 저 이 네 예 좀 나 너 나의 니가 내가 주인님").split(' ').toSet()
        private val QUERY_SPACE = Regex("[\u0009-\u000d\u0020\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]+")
        private val INTENT_PART = Regex("""[\p{L}\p{M}\p{N}\p{P}\p{S}]+""")
        private val INTENT_TERM = Regex("""[\p{L}\p{M}\p{N}]+""")
        private val LETTER = Regex("""\p{L}""")
        private val ONLY_JAMO = Regex("[\u1100-\u11ff\u3130-\u318f\ua960-\ua97f\ud7b0-\ud7ff]+")
        private val ORDINARY_ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_.-]*=[^=]+")
        private val ENGLISH_KEYWORD = Regex("(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]+")

        fun isReadOnly(tool: String, argv: List<String>): Boolean =
            tool in READ_ONLY_TOOLS || (tool == "wkappbot_cli" && argv.size >= 2 && argv[0] == "skill" && argv[1] in setOf("read", "search", "list"))
    }
}
