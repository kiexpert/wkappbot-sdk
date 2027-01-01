package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's AI mailbox tools: [AiNotificationCore] (the same class the JVM host runs) bound to the app Context. Callers keep their signatures; every
 * entry that needs the Context binds it first (idempotent).
 */
internal object AiNotificationTools {
    @Volatile private var ctx: Context? = null
    private fun bound(c: Context): AiNotificationCore { if (ctx == null) ctx = c.applicationContext ?: c; return core }
    private fun app(): Context = checkNotNull(ctx) { "AiNotificationTools used before it was bound to a Context" }

    private val core: AiNotificationCore = AiNotificationCore(
        resolver = object : PairingResolver {
            override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? =
                ClientSessions.withNamed(app(), token, task) ?: base?.let { ChatGptOAuth.withPairing(app(), token, it, task) }
            override fun registered() = pairings(app())
        },
        ownPackage = { app().packageName },
        sendGate = { argv -> CoreCommandGate.validate(app(), CoreCommandGate.cliLine(argv, null)) },
        onWakeQueued = { id, wake -> AiWakeRunner.onQueued(app(), id, wake) },
        store = object : NoticeStore {
            override fun get(key: String) = NoticeApps.prefs(app()).getString(key, null)
            override fun put(key: String, value: String) { NoticeApps.prefs(app()).edit().putString(key, value).apply() }
        },
        watch = { pairing, name, args -> GitHubWatchAndroid.call(app(), pairing, name, args) },
        screen = { NoticeWaker.snapshot() },
        onNoticeWake = { target ->
            // With the bell nudge on (owner-only switch) it is the single notice-nudging path for this app: the plain notice
            // wake and the bell would otherwise type into the same input at once. Off (default): the notice wake as before.
            if (AiBellNudge.isEnabled(app())) AiBellNudge.onNotice(app(), target)
            else NoticeWaker.offer(app(), target, { core.follow.stillWanted(target.session) }, { core.follow.tellOnce(target.session) }, core.follow.memory(target.session))
        },
        onMessageWake = { target ->
            // An ai_send message to a followed conversation that is not polling starts the bell nudge too; off (default)
            // nothing is added and the plain notice wake / the recipient's own wake target stay exactly as they were.
            if (AiBellNudge.isEnabled(app())) AiBellNudge.onNotice(app(), target)
        },
    )

    private fun pairings(c: Context) = ClientSessions.list(c).map { AiPairing(it.pairingId, it.name) } + ChatGptOAuth.pairings(c)
    internal fun registeredPairings(c: Context) = pairings(c.applicationContext ?: c)
    /** For the owner's recipient picker. Reads both pairing stores, each under its own lock. */
    fun syncRegistered(c: Context) = bound(c).mailbox.sync(pairings(c.applicationContext ?: c))

    val mailbox: AiMailbox get() = core.mailbox
    /** The shared core, bound to the app Context (for the dispatcher). */
    fun bind(c: Context): AiNotificationCore = bound(c)

    fun owns(name: String) = core.owns(name)
    fun rememberClient(session: String, clientName: String?) = core.rememberClient(session, clientName)
    fun addTools(arr: JSONArray): JSONArray = core.addTools(arr)
    fun registerSession(ctx: Context, token: String, base: String?, session: String) = bound(ctx).registerSession(token, base, session)
    fun inboxFor(ctx: Context, token: String, base: String?, session: String, noticeSession: String? = null): JSONArray? =
        bound(ctx).inboxFor(token, base, session, noticeSession)
    fun observe(pairing: AiPairing) = core.observe(pairing)
    fun <T> withCaller(ctx: Context, token: String, base: String?, task: (AiPairing) -> T): T? = bound(ctx).withCaller(token, base, task)
    fun cli(ctx: Context, token: String, base: String?, argv: List<String>, session: String? = null, noticeSession: String? = null): JSONObject =
        bound(ctx).cli(token, base, argv, session, noticeSession)
    fun call(ctx: Context, token: String, base: String?, name: String, args: JSONObject, session: String? = null, noticeSession: String? = null): JSONObject? =
        bound(ctx).call(token, base, name, args, session, noticeSession)
    internal fun seatOf(session: String?, name: String?): String? = AiNotificationCore.seatOf(session, name)
}
