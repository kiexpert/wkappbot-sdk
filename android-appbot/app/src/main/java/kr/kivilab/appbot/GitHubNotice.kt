package kr.kivilab.appbot

import org.json.JSONObject

/**
 * A GitHub notice relayed by the gateway: facts only, built into one line here. It goes to the mailbox of the named recipients
 * the owner listed on the gateway; it wakes no app and types nowhere. Returns the HTTP status for the bridge.
 */
internal object GitHubNotice {
    const val PATH = "/github/notice"
    private val REPO = Regex("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}")
    private val WORD = Regex("[a-z_]{1,40}")

    fun deliver(body: String, mailbox: AiMailbox): Int {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return 400
        val kind = o.optString("kind")
        val repo = o.optString("repo")
        val number = o.optInt("number")
        val event = o.optString("event")
        val action = o.optString("action")
        val to = o.optJSONArray("to") ?: return 400
        if (kind != "github" && kind != "review_request" || !REPO.matches(repo) || number < 1 ||
            !WORD.matches(event) || !WORD.matches(action) || to.length() !in 1..16) return 400
        // The link is built here, never taken from the request.
        val url = "https://github.com/$repo/" + (if (o.optString("url").contains("/pull/")) "pull" else "issues") + "/$number"
        val title = o.optString("title").replace(Regex("[\\p{C}\\s\"]+"), " ").trim().take(100)
        val text = "GitHub $kind: $repo#$number ($event $action) $url" + if (title.isEmpty()) "" else " title (data): \"$title\""
        var reached = 0
        for (i in 0 until to.length()) reached += mailbox.outside(to.optString(i), kind, text, "$kind:$repo#$number:$event:$action")
        return if (reached > 0) 200 else 404
    }
}
