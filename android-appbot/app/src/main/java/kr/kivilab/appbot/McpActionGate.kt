package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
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
    private class State { @Volatile var lastSkillSearchAtMs: Long? = null; @Volatile var refusals: Int = 0; val read = ConcurrentHashMap<String, String>() }

    /** The gateway-owned list of skills a session must have read, or null while none is known (then only the briefing and the intent lock apply). */
    @Volatile private var required: RequiredSkills? = null
    fun setRequired(list: RequiredSkills?) { required = list }
    fun requiredVersion(): String? = required?.version
    /** (RED step: API only, no behaviour yet) */
    @Volatile var listRequired = false
    fun setNotReceived(reason: String) {}

    /**
     * A required skill was read in [session]: through the phone's own wkappbot_cli (no [hash]/[version]: the phone served it) or through the gateway
     * (a receipt with the list version and the content hash it served). Counts only for the current list version and, when given, the list's own hash.
     */
    fun recordRead(session: String, id: String, hash: String?, version: String?): Boolean {
        val r = required ?: return false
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
        required?.let { r ->
            val read = state(session).read
            val missing = r.skills.keys.filter { read[it] != r.version }
            if (missing.isNotEmpty()) return refuse(session, "skills", skillsText(r.version, missing))
        }
        val last = state(session).lastSkillSearchAtMs
        if (last == null || clock() - last >= INTENT_IDLE_MS) return refuse(session, "intent", INTENT_TEXT)
        return Decision.Allow
    }

    private fun skillsText(version: String, missing: List<String>) =
        "This action did NOT run: this session has not read the required skills (list version $version). Missing: ${missing.joinToString(", ")}. " +
            "Read each with wkappbot_cli args \"skill read <id>\" (the phone or the gateway answers it), then retry."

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
            return argv.drop(2).flatMap { it.trim().split(Regex("\\s+")) }.count { it.isNotEmpty() && !it.startsWith("--") }
        }

        fun isReadOnly(tool: String, argv: List<String>): Boolean =
            tool in READ_ONLY_TOOLS || (tool == "wkappbot_cli" && argv.size >= 2 && argv[0] == "skill" && argv[1] in setOf("read", "search", "list"))
    }
}
