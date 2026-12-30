package kr.kivilab.appbot

import java.security.MessageDigest

/** A few strings that survive a restart of the app (per session, by a hash of its id); never in a tool result or a log. */
internal interface NoticeStore {
    fun get(key: String): String?
    fun put(key: String, value: String)

    class Memory : NoticeStore {
        private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }
}

/** Where a notice wakes: the chat app and conversation that were in front when the session read on-load. */
internal data class NoticeTarget(val session: String, val app: String, val title: String)

/**
 * A session that has read on-load follows the phone without asking: mailbox notices, events of the apps the owner picked (facts only,
 * as [NotificationEventGate] defines them), and a wake of its chat app while it is not polling.
 */
internal class NoticeFollow(
    private val core: AiNotificationCore,
    private val events: NotificationEventGate,
    private val store: NoticeStore,
    private val screen: () -> ChatSnap?,
    private val wake: (NoticeTarget) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Followed(val pairing: String, var seen: Long, var target: NoticeTarget? = null)

    private val followed = object : LinkedHashMap<String, Followed>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Followed>?) = size > MAX_FOLLOWED
    }
    private val picked = HashMap<String, Set<String>>()

    init {
        events.listener = ::event
        core.mailbox.onNotice = ::queued
    }

    /** Called after every tool call of a session that read on-load. Returns a line for its answer when something changed, else null. */
    fun follow(token: String, base: String?, session: String, client: String?, apps: Set<String>): String? {
        val key = key(session)
        client?.let { store.put("client:$key", it) }
        val name = client ?: store.get("client:$key")
        val pairing = core.withCaller(token, base) {
            core.observe(it)
            core.mailbox.register(it.id, session, name ?: it.name)
            it.id
        } ?: return null
        val state: Followed
        val first: Boolean
        synchronized(this) {
            val old = followed[session]
            first = old == null
            state = old ?: Followed(pairing, clock())
            state.seen = clock()
            followed[session] = state
        }
        val wanted = apps.sorted().take(NotificationEventGate.MAX_RULES).toSet()
        synchronized(this) {
            val now = events.checkSubscription(session)
            if (wanted.isEmpty()) { events.unsubscribe(session); picked.remove(session) }
            // Renewed when the pick changed or the subscription is within an hour of its end.
            else if (picked[session] != wanted || !now.optBoolean("ok") || now.optLong("expiresAt") - clock() < RENEW_MS) {
                events.subscribe(session, wanted.map { NotificationEventGate.Rule(RULE, it) }, McpSessionIds.TTL_MS)
                picked[session] = wanted
            }
        }
        val before = state.target
        val why = if (before == null) register(session, state, name) else null
        if (!first) return if (before == null && state.target != null) "AppBot wake: registered for this conversation." else null
        return "AppBot: this conversation now follows phone notices" +
            (if (wanted.isEmpty()) " (the owner has picked no app for device events yet)" else " and events of ${wanted.size} app(s)") +
            "; read them with ai_recv. Wake: " + (if (state.target != null) "registered for this conversation." else "not registered ($why).")
    }

    /** Remembers the chat app and conversation in front, or says why not. A restart keeps what was remembered. */
    private fun register(session: String, state: Followed, client: String?): String? {
        val app = ChatWakeRule.appFor(client) ?: return "this client is not a chat app of the phone"
        val key = "wake:" + key(session)
        store.get(key)?.split('\n', limit = 2)?.takeIf { it.size == 2 && it[0] == app }?.let {
            state.target = NoticeTarget(session, it[0], it[1])
            return null
        }
        val snap = runCatching(screen).getOrNull() ?: return "AppBot cannot read the screen now"
        if (snap.app != app) return "the chat app is not in front"
        if (ChatWakeRule.input(snap) == null) return "no input field in front"
        val title = ChatWakeRule.title(snap)
        if (title.isBlank() || '\n' in title) return "no conversation title to tell it apart"
        store.put(key, "$app\n$title")
        state.target = NoticeTarget(session, app, title)
        return null
    }

    /** Null unless this session may be woken now: seen lately, the newest one of its chat app, and not polling. */
    @Synchronized private fun wakeable(session: String): NoticeTarget? {
        val state = followed.entries.firstOrNull { it.key == session }?.value ?: return null
        val target = state.target ?: return null
        if (clock() - state.seen > SEEN_MS) return null
        if (followed.values.any { it.target?.app == target.app && it.seen > state.seen }) return null
        return target.takeUnless { core.mailbox.polling(state.pairing, session) }
    }

    /** For the trailing and repeated tries: still wakeable and something unread. */
    fun stillWanted(session: String): Boolean {
        if (wakeable(session) == null) return false
        val pairing = synchronized(this) { followed.entries.firstOrNull { it.key == session }?.value?.pairing } ?: return false
        return core.mailbox.waiting(pairing, session) > 0
    }

    private fun event(session: String, e: NotificationEventGate.Event) {
        val pairing = synchronized(this) { followed.entries.firstOrNull { it.key == session }?.value?.pairing } ?: return
        if (!core.mailbox.event(pairing, session, e.toJson().toString())) return
        // The chat app's own notification ("answer ready") must not wake it, or every answer starts the next one.
        wakeable(session)?.takeIf { it.app != e.packageName }?.let(wake)
    }

    /** A notice was queued for [pairing]: wake what it is for. */
    private fun queued(pairing: String, session: String?) {
        val sessions = synchronized(this) { followed.entries.filter { it.value.pairing == pairing && (session == null || it.key == session) }.map { it.key } }
        for (s in sessions) wakeable(s)?.let(wake)
    }

    private fun key(session: String) =
        MessageDigest.getInstance("SHA-256").digest(session.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    companion object {
        private const val RULE = "owner"
        private const val MAX_FOLLOWED = 128
        /** A conversation that made no call for this long is not woken. */
        const val SEEN_MS = 2L * 3600_000
        private const val RENEW_MS = 3600_000L
    }
}
