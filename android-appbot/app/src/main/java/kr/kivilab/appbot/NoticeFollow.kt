package kr.kivilab.appbot

import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

/** Where a notice wakes: the chat app and conversation that were in front when the session's subscribe call arrived. */
internal data class NoticeTarget(val session: String, val app: String, val title: String)

/**
 * A session that has made its subscribe call follows the phone: mailbox notices, events of the apps the owner picked (facts only,
 * as [NotificationEventGate] defines them), and a wake of its chat app while it is not polling.
 */
internal class NoticeFollow(
    private val core: AiNotificationCore,
    private val events: NotificationEventGate,
    private val store: NoticeStore,
    private val screen: () -> ChatSnap?,
    private val wake: (NoticeTarget) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The bell nudge's own wake path for a queued ai_send message; empty in the pure core when no phone wires it. */
    private val messageWake: (NoticeTarget) -> Unit = {},
) {
    private class Followed(val pairing: String, var seen: Long, var target: NoticeTarget? = null, var told: Boolean = false)

    private val followed = object : LinkedHashMap<String, Followed>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Followed>?) = size > MAX_FOLLOWED
    }
    private val picked = HashMap<String, Set<String>>()

    private var savedAt = 0L

    init {
        load()
        events.listener = ::event
        core.mailbox.onNotice = ::queued
        core.mailbox.onSent = ::sent
        core.mailbox.onRevoked = ::forget
    }

    /**
     * The conversations with a target, for the next start of the app: without them a message after a restart finds nobody to
     * wake until the sleeping conversation calls by itself. A session is stored under its seat key, never its own id, and
     * stays under that key until its next call ([follow]).
     */
    private fun save() {
        val rows = org.json.JSONArray()
        followed.entries.toList().forEach { (session, state) ->
            val target = state.target ?: return@forEach
            rows.put(org.json.JSONObject().put("seat", seat(session)).put("pairing", state.pairing).put("app", target.app)
                .put("title", target.title).put("seen", state.seen))
        }
        store.put(FOLLOWED, rows.toString())
        savedAt = clock()
    }

    private fun load() {
        val text = store.get(FOLLOWED) ?: return
        val rows = runCatching { org.json.JSONArray(text) }.getOrNull() ?: return
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            val (seat, pairing, app, title) = listOf("seat", "pairing", "app", "title").map { o.optString(it) }
            val seen = o.optLong("seen").coerceAtMost(clock())
            if (!SEAT.matches(seat) || pairing.isBlank() || app.isBlank() || title.isBlank() || clock() - seen > MESSAGE_SEEN_MS) continue
            followed[seat] = Followed(pairing, seen, NoticeTarget(seat, app, title))
        }
    }

    /** The owner revoked [pairing]: its conversations are followed no more and leave the store. */
    @Synchronized private fun forget(pairing: String) {
        if (followed.values.removeAll { it.pairing == pairing }) save()
    }

    // The screen is read on its own thread with a time limit, so the call that asked still answers fast.
    private val reader = Executors.newCachedThreadPool { r -> Thread(r, "notice-detect").apply { isDaemon = true } }

    /** The session's mailbox seat key (journal id), the same key ai_recv/ai_send/ai_ack use. [session] itself is the raw MCP session id events and notices are addressed to. */
    private fun seat(session: String) = if (SEAT.matches(session)) session else LocalAiTools.journalId(session)

    /**
     * The subscribe call ([detect]) and every later call of that session. With [detect] a session that has no wake target
     * looks for one now, and the line for its answer is returned; without it the subscription is only renewed.
     */
    fun follow(token: String, base: String?, session: String, client: String?, apps: Set<String>, detect: Boolean): String? {
        val key = key(session)
        client?.let { store.put("client:$key", it) }
        val name = client ?: store.get("client:$key")
        val pairing = core.withCaller(token, base) {
            core.observe(it)
            core.mailbox.register(it.id, seat(session), name ?: it.name)
            it.id
        } ?: return null
        val state = synchronized(this) {
            // A conversation kept over a restart is back: it goes on under its own session id.
            val kept = followed.remove(seat(session))?.takeIf { it.pairing == pairing }?.target?.copy(session = session)
            (followed[session] ?: Followed(pairing, clock(), kept)).also {
                it.seen = clock(); it.told = false; followed[session] = it
                if (it.target != null && (kept != null || clock() - savedAt >= SAVE_MS)) save()
            }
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
        if (!detect) return null
        val why = if (state.target == null) register(session, state, name) else null
        return "AppBot subscribed: this conversation follows phone notices" +
            (if (wanted.isEmpty()) " (the owner has picked no app for device events yet)" else " and events of ${wanted.size} app(s)") +
            (if (state.target != null) ". Wake target: registered for this conversation." else
                ". No wake target ($why): read notices with ai_recv; they also come with your next tool results.")
    }

    /** Remembers the chat app and conversation in front, or says why not. A restart keeps what was remembered. */
    private fun register(session: String, state: Followed, client: String?): String? {
        val app = ChatWakeRule.appFor(client) ?: return "this client is not a chat app of the phone"
        val key = "wake:" + key(session)
        store.get(key)?.split('\n', limit = 2)?.takeIf { it.size == 2 && it[0] == app && it[1].isNotBlank() }?.let {
            synchronized(this) { state.target = NoticeTarget(session, it[0], it[1]); save() }
            return null
        }
        val snap = runCatching { reader.submit(Callable { screen() }).get(DETECT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            ?: return "AppBot cannot read the screen now"
        if (snap.app != app) return "the chat app is not in front"
        // The caller is answering while its call runs: without a stop button the front conversation is someone else's.
        if (!ChatWakeRule.busy(snap)) return "the conversation in front is not the one answering this call"
        if (ChatWakeRule.input(snap) == null) return "no input field in front"
        val title = ChatWakeRule.title(snap)
        if (title.isBlank() || '\n' in title) return "no conversation title to tell it apart"
        if (title.trim().lowercase() in DEFAULT_TITLES) return "the conversation still has the app's default title"
        val taken = synchronized(this) {
            followed.values.any { it !== state && it.target?.app == app && it.target?.title == title && clock() - it.seen < HELD_MS }
        }
        if (taken) return "that conversation is another session's wake target"
        store.put(key, "$app\n$title")
        synchronized(this) { state.target = NoticeTarget(session, app, title); save() }
        return null
    }

    /** Null unless this session may be woken now: seen within [within], the newest one of its chat app, and not polling. */
    @Synchronized private fun wakeable(session: String, within: Long = SEEN_MS): NoticeTarget? {
        val state = followed.entries.firstOrNull { it.key == session }?.value ?: return null
        return reachable(state, within)?.takeUnless { core.mailbox.polling(state.pairing, seat(session)) }
    }

    /** [wakeable] apart from the polling: the target of [state] while it is fresh enough and the newest of its chat app. */
    private fun reachable(state: Followed, within: Long): NoticeTarget? {
        val target = state.target ?: return null
        if (clock() - state.seen > within) return null
        if (followed.values.any { it.target?.app == target.app && it.seen > state.seen }) return null
        return target
    }

    /** True when an ai_send to [seatKey] of [pairing] (null: the pairing's own recipient) has a conversation to wake, other than [sender]'s. */
    @Synchronized fun reaches(pairing: String, seatKey: String?, sender: String? = null): Boolean =
        followed.entries.toList().any { (session, state) ->
            state.pairing == pairing && (seatKey == null || seat(session) == seatKey) && seat(session) != sender &&
                reachable(state, MESSAGE_SEEN_MS) != null
        }

    /** True once per unread batch: the next notification comes only after the session has called again. */
    @Synchronized fun tellOnce(session: String): Boolean {
        val state = followed.entries.firstOrNull { it.key == session }?.value ?: return false
        return !state.told.also { state.told = true }
    }

    /** The typed-phrase memory of [session]'s target; kept in the store, so it outlives a restart. */
    fun memory(session: String): WakeMemory = object : WakeMemory {
        private val key = "typed:" + key(session)
        override var typed: Boolean
            get() = store.get(key) == "1"
            set(value) = store.put(key, if (value) "1" else "")
    }

    /** For the trailing and repeated tries: still wakeable and something unread. */
    fun stillWanted(session: String): Boolean {
        if (wakeable(session) == null) return false
        val pairing = synchronized(this) { followed.entries.firstOrNull { it.key == session }?.value?.pairing } ?: return false
        return core.mailbox.waiting(pairing, seat(session), session) > 0
    }

    /** The mailbox seat key of [session] (journal id): the same key ai_recv/ai_send/ai_ack use. */
    fun seatKey(session: String): String = seat(session)

    /** The followed state of [session]; read through the entries, so a lookup never changes the access-order LRU. */
    private fun state(session: String): Followed? = followed.entries.firstOrNull { it.key == session }?.value

    /** The pairing that owns [session]'s followed seat, or null when the session is not followed. */
    @Synchronized fun pairingOf(session: String): String? = state(session)?.pairing

    /** The registered conversation target (app and title) of [session], or null. */
    @Synchronized fun targetOf(session: String): NoticeTarget? = state(session)?.target

    /** The registered conversation target of the mailbox seat [seatKey], or null (read-only, for the bell nudge). */
    @Synchronized fun targetForSeat(seatKey: String): NoticeTarget? =
        followed.entries.firstOrNull { seat(it.key) == seatKey }?.value?.target

    /** The conversation title registered for the mailbox seat [seatKey] in [app], or null when none is known. */
    @Synchronized fun titleForSeat(seatKey: String, app: String): String? =
        followed.entries.firstOrNull { seat(it.key) == seatKey && it.value.target?.app == app }?.value?.target?.title
            ?.takeIf { it.isNotBlank() }

    /** The raw MCP session id followed under mailbox seat [seatKey], or null. */
    @Synchronized fun sessionForSeat(seatKey: String): String? =
        followed.entries.firstOrNull { seat(it.key) == seatKey }?.key

    /** Followed conversations that may be woken now (seen lately, newest of their app, not polling), for [app] or any app. */
    @Synchronized fun wakeTargets(app: String? = null): List<Pair<String, NoticeTarget>> =
        followed.entries.toList().mapNotNull { (session, state) ->
            val target = wakeable(session) ?: return@mapNotNull null
            if (app != null && target.app != app) return@mapNotNull null
            state.pairing to target
        }

    private fun event(session: String, e: NotificationEventGate.Event) {
        val pairing = synchronized(this) { followed.entries.firstOrNull { it.key == session }?.value?.pairing } ?: return
        if (!core.mailbox.event(pairing, session, e.toJson().toString())) return
        // The chat app's own notification ("answer ready") must not wake it, or every answer starts the next one.
        wakeable(session)?.takeIf { it.app != e.packageName }?.let(wake)
    }

    /** A notice was queued for [pairing]: wake what it is for. */
    private fun queued(pairing: String, session: String?) {
        val sessions = synchronized(this) { followed.entries.filter { it.value.pairing == pairing && (session == null || it.key == session || seat(it.key) == session) }.map { it.key } }
        for (s in sessions) wakeable(s)?.let(wake)
    }

    /**
     * An ai_send message was queued for [seatKey] (the mailbox seat key, or null for the pairing's own seat) of
     * [pairing]: the same followed conversations as a device notice, but only the bell nudge's own wake path so the plain
     * notice wake is unchanged. Without this an ai_send never reached the bell, which only a device notice or a foreground
     * event could start.
     */
    private fun sent(pairing: String, seatKey: String?) {
        val sessions = synchronized(this) { followed.entries.filter { it.value.pairing == pairing && (seatKey == null || seat(it.key) == seatKey) }.map { it.key } }
        for (s in sessions) wakeable(s, MESSAGE_SEEN_MS)?.let(messageWake)
    }

    private fun key(session: String) =
        MessageDigest.getInstance("SHA-256").digest(session.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    companion object {
        private const val RULE = "owner"
        private const val MAX_FOLLOWED = 128
        /** A conversation that made no call for this long is not woken by a device notice or event. */
        const val SEEN_MS = 2L * 3600_000
        /** An ai_send is meant for that one AI, so it wakes for as long as a session lives and a message is kept. */
        private const val MESSAGE_SEEN_MS = McpSessionIds.TTL_MS
        private const val FOLLOWED = "followed"
        /** How often a mere "seen again" is written. */
        private const val SAVE_MS = 60_000L
        private val SEAT = Regex("^local-[0-9a-f]{32}$")
        /** A conversation another session called from this recently stays that session's. */
        const val HELD_MS = 10L * 60_000
        private const val DETECT_MS = 1500L
        /** Titles every fresh conversation carries, so they tell none apart. */
        private val DEFAULT_TITLES = setOf("new chat", "새 채팅")
        private const val RENEW_MS = 3600_000L
    }
}
