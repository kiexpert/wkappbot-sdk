package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Read-only Codex usage for the phone's ChatGPT-plan sector: the same `GET /backend-api/wham/usage` request Codex's own
 * `/status` makes, sent with the owner's saved plan sign-in. Token renewal goes through [ChatGptPlanAuth.renew], the one
 * owner shared with the sector, so a usage read can never spend a refresh token beside a running sector. Every failure
 * answers `unverified` with a reason; no token, account id or guessed percentage ever reaches the answer.
 * Contract: `android-appbot/docs/agent-usage-contract.md`.
 */
internal object ChatGptUsage {
    const val ENDPOINT = "https://chatgpt.com/backend-api/wham/usage"
    const val MODEL = "codex"

    fun fetch(
        network: ChatGptNetwork,
        tokens: ChatGptTokenStore,
        nowMillis: Long = System.currentTimeMillis(),
        play: Boolean = false
    ): JSONObject {
        if (play) return AgentUsage.unverified(MODEL, "not_available_in_this_build",
            "the Google Play build does not sign in to a ChatGPT plan, so no Codex usage is read")
        if (tokens.load() == null) return AgentUsage.unverified(MODEL, "not_signed_in",
            "the ChatGPT plan is not signed in on this phone; send Agent.cmd --model codex to get a sign-in address")
        val token = try {
            ChatGptPlanAuth.renew(network, tokens, nowMillis = nowMillis)
        } catch (e: Exception) {
            return AgentUsage.unverified(MODEL, "token_refresh_failed",
                "the ChatGPT plan sign-in could not be renewed (${e.javaClass.simpleName}); send Agent.cmd --model codex to sign in again")
        }
        val headers = linkedMapOf("Authorization" to "Bearer ${token.accessToken}", "Accept" to "application/json")
        AgentUsage.accountIdFromIdToken(token.idToken)?.let { headers["ChatGPT-Account-Id"] = it }
        val response = try {
            network.request(ChatGptHttpRequest("GET", ENDPOINT, headers, ""))
        } catch (e: Exception) {
            return AgentUsage.unverified(MODEL, "network_error",
                "the usage endpoint could not be reached (${e.javaClass.simpleName}); no percentage was read")
        }
        return AgentUsage.fromWhamUsage(MODEL, response.status, response.headers, response.body, nowMillis / 1000)
    }

    /**
     * The live answer, or — only when live is not verified — the local `codex_balance.json` [snapshotText] annotated with
     * its recorded time (`asOf`) and the live failure reason (`liveReason`). A snapshot with no recorded time, a passed
     * reset time, or no real remainingPct is `unverified`; an unreadable snapshot leaves the live answer in place.
     */
    fun withSnapshot(live: JSONObject, snapshotText: String?, nowMillis: Long = System.currentTimeMillis()): JSONObject {
        if (live.optString("status") == AgentUsage.STATUS_VERIFIED || snapshotText == null) return live
        val reason = live.optString("reason").ifBlank { null }
        val snapshot = AgentUsage.fromBalanceJson(MODEL, snapshotText, nowSeconds = nowMillis / 1000, liveReason = reason)
        if (snapshot.optString("reason") == "invalid_balance_snapshot") return live
        return snapshot
    }
}
