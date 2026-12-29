package kr.kivilab.appbot

import org.json.JSONObject

/** When an anonymous GitHub read is refused: say why, and use the paired owner's matching enrollment when there is one. */
internal object GitHubAccess {
    const val NOT_PAIRED = "github_connection_not_paired"
    const val HOW_TO_PAIR = "Connect this client through the WKAppBot Device Bridge OAuth endpoint " +
        "(https://wkappbot-mcp.kiexpert.workers.dev/mcp) and approve the pairing on the phone. Then run wkappbot_cli with args " +
        "[\"git\",\"login\"] and sign in to GitHub for this repository on the second tab of the AppBot app."
    private const val SIGN_IN = "Run wkappbot_cli with args [\"git\",\"login\"] and sign in to GitHub for this repository on the second tab of the AppBot app."

    fun resolve(public: JSONObject, release: Boolean, paired: Boolean, owner: (() -> JSONObject)?,
                statuses: Set<Int> = setOf(401, 403, 404)): JSONObject {
        val status = public.optInt("http_status", 0)
        if (public.optString("stage") == "log_download" || status !in statuses) return public
        fun explain(reason: String, help: String) = JSONObject(public.toString()).put("owner_error", reason).put("owner_help", help)
        if (!release) return explain("github_owner_access_not_in_this_build",
            "Install the signed AppBot release build. $HOW_TO_PAIR")
        if (!paired) return explain(NOT_PAIRED, HOW_TO_PAIR)
        if (owner == null) return public
        val reply = owner()
        // A provider answer (success, or an error with its own status) stands; an enrollment refusal keeps the anonymous reply.
        if (!reply.has("error") || reply.has("http_status")) return reply
        return explain(reply.optString("error"), reply.optString("message").ifEmpty { SIGN_IN })
    }

    /** GitHub refuses anonymous job-log downloads even for public repositories. */
    fun explainLogs(reply: JSONObject): JSONObject {
        if (reply.optString("error") != "github_access_denied" || reply.optString("stage") != "github_api" ||
            reply.optInt("http_status") !in setOf(401, 403)) return reply
        return JSONObject(reply.toString()).put("reason", "github_sign_in_required_for_job_logs").put("how_to_sign_in",
            "GitHub requires a signed-in user to download Actions job logs, even for public repositories. " +
                (if (reply.optString("owner_error") == NOT_PAIRED) HOW_TO_PAIR else SIGN_IN))
    }
}
