package kr.kivilab.appbot

import org.json.JSONObject

/** One guard decision: verdict is allow | warn | block. */
data class HarnessVerdict(val verdict: String, val text: String = "", val skill: String? = null) {
    val blocks: Boolean get() = verdict == "block"
}

/**
 * harness-core on the phone: the same pure decision the Worker runs (services/wksig/src/harness-core.js), pinned by docs/guide/harness-stub-fixture.json
 * until the extracted kih module and its verdict fixture land. decide() never throws, and a crash allows (only an explicit block blocks).
 * The local MCP is the call site here: every tools/call is judged BEFORE it runs, before anything is recorded.
 */
object HarnessCore {
    const val VERSION = "stub-0"
    fun decide(tool: String, args: JSONObject, caller: Caller, recentRows: List<JSONObject>): HarnessVerdict = runCatching {
        if (args.optBoolean("__harness_test_block", false)) HarnessVerdict("block", "harness-core test rule: this call is blocked.", "harness-test")
        else HarnessVerdict("allow")
    }.getOrDefault(HarnessVerdict("allow"))
}
