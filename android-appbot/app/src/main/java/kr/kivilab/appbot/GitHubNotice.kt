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

    fun deliver(body: String, mailbox: AiMailbox, registry: GitHubWatchRegistry? = null, registered: Set<String> = emptySet(),
                persistWatch: () -> Boolean = { false }, stillEnrolled: (Long,String) -> Boolean = { _,_ -> false }): Int {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return 400
        val kind = o.optString("kind")
        val repo = o.optString("repo")
        val number = o.optInt("number")
        val event = o.optString("event")
        val action = o.optString("action")
        val to = o.optJSONArray("to") ?: return 400
        val dynamic=o.optBoolean("registry",false)
        if (kind != "github" && kind != "review_request" || !REPO.matches(repo) || number < 1 ||
            !WORD.matches(event) || !WORD.matches(action) || to.length() !in (if(dynamic) 0..16 else 1..16)) return 400
        // The link is built here, never taken from the request.
        val pull=if(dynamic)o.optBoolean("pull",false) else o.optString("url").contains("/pull/")
        val repoId=o.optLong("repoId",0)
        val delivery=o.optString("delivery")
        if(dynamic && (!pull || repoId<=0 || !Regex("[0-9a-fA-F-]{36}").matches(delivery)))return 400
        val url = "https://github.com/$repo/" + (if (pull) "pull" else "issues") + "/$number"
        val text = "GitHub $kind: $repo#$number ($event $action) $url"
        var reached = 0
        val topic="$kind:$repo#$number:$event:$action"
        for (i in 0 until to.length()) reached += mailbox.outside(to.optString(i), kind, text, topic)
        if(dynamic) {
            if(registry==null)return if(reached>0)200 else 503
            // Existing local owner repository binding and current pairing are independently verified.
            if(!stillEnrolled(repoId,repo))return 503
            val admission=registry.acceptVerifiedFact(GitHubWatchRegistry.Fact(repoId,repo,pull,number,event,action),registered) { pairing ->
                mailbox.outsidePairing(pairing,kind,text,delivery)
            }
            val stored=admission.recipients.isEmpty() || persistWatch()
            return if(admission.ok && stored)200 else 503
        }
        return if (reached > 0) 200 else 404
    }
}
