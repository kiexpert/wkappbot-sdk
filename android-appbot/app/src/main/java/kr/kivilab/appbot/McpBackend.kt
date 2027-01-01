package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Runs one wkappbot_cli argv of a local sector through the app's own front door; the second value is true for a refusal or an error. */
internal typealias SectorCli = (List<String>) -> Pair<String, Boolean>

/** Everything [McpDispatcher] needs from its host that is not shared code: the phone's Android services, or the JVM host's fixtures. */
internal interface McpBackend {
    /** A debuggable build: `__gate_probe` decides without running the tool. */
    val debuggable: Boolean
    /** The debuggable-only stateless-QA bypass of the locks (never true in a release build or the JVM host). */
    fun gateBypassed(): Boolean
    fun serverVersion(): String
    /** The tools/list tools of the phone (host tools, or the core's plus the fallback). */
    fun toolList(): JSONArray
    /** Runs one tool body (the Android verbs). */
    fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?): JSONObject
    /** A secret shown on the phone's screen that no answer may carry, while it is live. */
    fun liveSecret(): String? = null
    /**
     * [callTool] with the connection a refused owner write may ask the owner about; only the phone has a card to raise.
     * [screenMetaAllowed] is true when this call may see the focus/IME screen fields of core_status.precheck (a session
     * that passed the subscribe step, or a local caller that never goes through it).
     */
    fun callToolAsking(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?, ownerAsk: OwnerAsk?,
                       screenMetaAllowed: Boolean = false): JSONObject =
        callTool(name, args, ownerGitOAuth, callerKey, controlReturn)
    /** An OAuth caller with no pairing yet (observed only; the owner approves). */
    fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean)
    /** code_wait for [owner] (pairing + session, already checked by the dispatcher): the CodeRouting JSON ({ok, code|error, ...}). */
    fun codeWait(owner: String, service: String, timeoutMs: Long): JSONObject
    /** The signed core's output budget stage (null = no core). */
    fun coreBudget(request: String): String?
    /** The app's files folder for `--file` briefs (null = none). */
    fun filesDir(): File?
    /** True when this host itself runs sectors for [model]; the default host runs none, so the call goes to a paired AI. */
    fun runsLocally(model: String): Boolean = false
    /** False while that sector could only answer with a sign-in request or a refusal. */
    fun localReady(model: String): Boolean = true
    /** Starts one local sector and returns its receipt ({ok, sectorId | error, ...}); the answer comes later through [deliver]. [newLogin] as in AgentDispatch. */
    fun localSector(model: String, brief: String, newLogin: Boolean, cli: SectorCli, deliver: (String) -> Unit): JSONObject =
        JSONObject().put("ok", false).put("error", "no_local_sectors").put("message", "this host runs no local sectors")
    /** Explicit opt-in install of a local model CLI (`Agent.cmd --model M --install [--version V]`); a host with no local installer refuses. */
    fun agentInstall(model: String, version: String? = null): JSONObject =
        JSONObject().put("ok", false).put("error", "no_local_install").put("message", "this host installs no local model CLI for $model")
    /** Read-only model usage (`agent usage [--model M]`): the host's honest snapshot (status verified | unverified); a host with no source answers unverified. */
    fun agentUsage(model: String): JSONObject =
        AgentUsage.unverified(model, "no_local_usage_source", "this host has no usage source for $model")
    /** Answers a `skill ...` or `reflex ...` command for a session that lives inside this host (a local sector, a loopback client) and never meets the gateway; null when this host has no skill catalogue. */
    fun skillCommand(argv: List<String>): Pair<String, Boolean>? = null
    /** UI/status hooks of the foreground service. */
    fun noteCall(name: String) {}
    /** Packages whose notifications become device events, as the owner picked them (none at first). */
    fun noticeApps(): Set<String> = emptySet()
    fun noteError(text: String?) {}
    fun refresh() {}
    /** Google Play build: one explicit action at a time. [playIsAction] marks the tools it guards; [playBegin] false = refuse as busy. */
    fun playIsAction(tool: String): Boolean = false
    fun playBegin(): Boolean = true
    fun playEnd() {}
    /** Recorded flows: where their files live, what a call aims at (before it runs), and what a replay step meets. */
    fun flowDir(): File? = filesDir()?.let { File(it, "flows") }
    /** What a call aims at, {package, name, label, password}; null when it cannot be asked, which counts as secret. */
    fun flowDescribe(tool: String, args: JSONObject, argv: List<String>): JSONObject? = JSONObject().put("password", false)
    fun flowFront(): String? = null
    fun flowLabel(words: List<String>): String? = null
    fun flowSeal(data: String): String? = null
    fun flowLocked(): Boolean = false
    fun flowAwait(words: List<String>, timeoutMs: Long): String? = null
    /** a11y_windows / a11y_screenshot on the explicit continuation, limited to AppBot's own window ([OwnWindowPolicy]). A host without windows refuses. */
    fun ownWindowRead(name: String, args: JSONObject): JSONObject = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text")
        .put("text", JSONObject().put("error", "window_refused").put("message", "This host cannot read AppBot's own window.").toString())))
        .put("isError", true)
}
