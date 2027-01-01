package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Read-only Codex usage for the phone's ChatGPT-plan sector: the same `GET /backend-api/wham/usage` request Codex's own
 * `/status` makes, sent with the owner's saved plan sign-in. Every failure answers `unverified` with a reason; no token,
 * account id or guessed percentage ever reaches the answer. Pure Kotlin (interfaces only), so JVM tests drive it.
 */
internal object ChatGptUsage {
    const val ENDPOINT = "https://chatgpt.com/backend-api/wham/usage"
    const val MODEL = "codex"
    private const val REFRESH_MARGIN_MILLIS = 60_000L

    fun fetch(
        network: ChatGptNetwork,
        tokens: ChatGptTokenStore,
        nowMillis: Long = System.currentTimeMillis(),
        play: Boolean = false
    ): JSONObject {
        if (play) return AgentUsage.unverified(MODEL, "not_available_in_this_build",
            "the Google Play build does not sign in to a ChatGPT plan, so no Codex usage is read")
        var token = tokens.load() ?: return AgentUsage.unverified(MODEL, "not_signed_in",
            "the ChatGPT plan is not signed in on this phone; send Agent.cmd --model codex to get a sign-in address")
        if (token.expiresAtMillis - nowMillis < REFRESH_MARGIN_MILLIS) {
            token = try {
                ChatGptPlanAuth.refresh(network, token).also { tokens.save(it) }
            } catch (e: Exception) {
                return AgentUsage.unverified(MODEL, "token_refresh_failed",
                    "the ChatGPT plan sign-in could not be renewed (${e.javaClass.simpleName}); send Agent.cmd --model codex to sign in again")
            }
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
}
