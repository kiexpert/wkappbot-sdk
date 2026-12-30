package kr.kivilab.appbot

import java.security.MessageDigest

/** Which app a chat client lives in. The control names are not yet read from a real screen: a wrong one gives input_not_found, nothing typed. */
internal object ChatWake {
    const val PHRASE = "AppBot 알림: ai_recv 확인"
    private val TABLE = listOf(
        setOf("claude-ai") to WakeTarget("com.anthropic.claude", "Chat with Claude", "Send message", PHRASE),
        setOf("openai-mcp", "chatgpt") to WakeTarget("com.openai.chatgpt", "Ask ChatGPT", "Send prompt", PHRASE),
    )

    /** Exact client names only: a cloud or command-line client is not the chat app of this phone. Null when unknown or two rows fit. */
    fun forClient(client: String?): WakeTarget? = TABLE.filter { client?.lowercase() in it.first }.singleOrNull()?.second
}

/** A few strings that survive a restart of the app (the client name of a session, by a hash of its id). */
internal interface NoticeStore {
    fun get(key: String): String?
    fun put(key: String, value: String)

    class Memory : NoticeStore {
        private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }
}

/**
 * A session that has read on-load follows the phone without asking: mailbox notices, events of the apps the owner picked (facts only,
 * as [NotificationEventGate] defines them), and a wake of its chat app while it is not polling. Renewed by every later tool call.
 */
internal class NoticeFollow(
    private val core: AiNotificationCore,
    private val events: NotificationEventGate,
    private val store: NoticeStore,
    private val wake: (String, WakeTarget) -> Unit,
) {
    private val followed = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_FOLLOWED
    }
    private val picked = HashMap<String, Set<String>>()

    init {
        events.listener = ::event
        core.mailbox.onNotice = ::queued
    }

    /** Returns the line for the on-load answer the first time this session follows, else null. */
    fun follow(token: String, base: String?, session: String, client: String?, apps: Set<String>): String? {
        val key = key(session)
        client?.let { store.put(key, it) }
        val name = client ?: store.get(key)
        val pairing = core.withCaller(token, base) {
            core.observe(it)
            core.mailbox.register(it.id, session, name ?: it.name)
            it.id
        } ?: return null
        val target = ChatWake.forClient(name)
        if (target != null) core.mailbox.setWake(pairing, session, target)
        val first = synchronized(this) { followed.put(session, pairing) == null }
        val wanted = apps.sorted().take(NotificationEventGate.MAX_RULES).toSet()
        synchronized(this) {
            if (wanted.isEmpty()) { events.unsubscribe(session); picked.remove(session) }
            else if (picked[session] != wanted || !events.checkSubscription(session).optBoolean("ok")) {
                events.subscribe(session, wanted.map { NotificationEventGate.Rule(RULE, it) }, McpSessionIds.TTL_MS)
                picked[session] = wanted
            }
        }
        if (!first) return null
        return "AppBot: this conversation now follows phone notices" +
            (if (wanted.isEmpty()) " (the owner has picked no app for device events yet)" else " and events of ${wanted.size} app(s)") +
            "; read them with ai_recv." +
            (if (target == null) " No wake: this client's app is not known, so it must poll ai_recv." else " AppBot can wake ${target.app}.")
    }

    private fun event(session: String, e: NotificationEventGate.Event) {
        val pairing = synchronized(this) { followed[session] } ?: return
        if (!core.mailbox.event(pairing, session, e.toJson().toString())) return
        // The chat app's own notification ("answer ready") must not wake it, or every answer starts the next one.
        val address = core.mailbox.addressOf(pairing, session) ?: return
        core.mailbox.wakeFor(address)?.takeIf { it.app != e.packageName }?.let { wake(address, it) }
    }

    /** A notice was queued for [pairing]: wake each followed conversation it is for, when it is not polling. */
    private fun queued(pairing: String, session: String?) {
        val sessions = synchronized(this) { followed.filter { it.value == pairing && (session == null || it.key == session) }.keys.toList() }
        for (s in sessions) {
            val address = core.mailbox.addressOf(pairing, s) ?: continue
            core.mailbox.wakeFor(address)?.let { wake(address, it) }
        }
    }

    private fun key(session: String) =
        MessageDigest.getInstance("SHA-256").digest(session.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    private companion object {
        const val RULE = "owner"
        const val MAX_FOLLOWED = 128
    }
}
