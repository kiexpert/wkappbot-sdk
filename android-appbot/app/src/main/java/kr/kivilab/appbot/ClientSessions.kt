package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's one [ClientRegistry]: same logic as the JVM host runs, backed by SharedPreferences. Every call that needs the token store binds it to the
 * app Context first (idempotent); the session state and the locks need no Context, so existing callers keep their signatures.
 */
object ClientSessions {
    private const val KEY_TOKENS = "named_tokens" // JSON array: [{"tokenSha256":"...","name":"..."}]

    private class PrefsStore(private val ctx: Context) : TokenStore {
        private fun prefs() = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        override fun read(): String? = prefs().getString(KEY_TOKENS, null)
        override fun legacyToken(): String? = prefs().getString(McpServer.KEY_TOKEN, null)
        @Synchronized override fun write(json: String): Boolean = prefs().edit().putString(KEY_TOKENS, json).commit()
        @Synchronized override fun writeRevocation(json:String,pairingId:String):Boolean {
            val p=prefs();return WatchRevocationJournal.mark(p,p.edit().putString(KEY_TOKENS,json),setOf(pairingId)).commit()
        }
        @Synchronized fun watchRevocations()=WatchRevocationJournal.pending(prefs())
        @Synchronized fun ackWatchRevocations(ids:Set<String>)=WatchRevocationJournal.ack(prefs(),ids)
        override fun forgetLegacy() { prefs().edit().remove(McpServer.KEY_TOKEN).commit() }
    }

    private class LateStore : TokenStore {
        @Volatile var delegate: TokenStore? = null
        private fun d() = checkNotNull(delegate) { "ClientSessions used before it was bound to a Context" }
        override fun read() = d().read()
        override fun legacyToken() = d().legacyToken()
        override fun write(json: String) = d().write(json)
        override fun writeRevocation(json:String,pairingId:String)=d().writeRevocation(json,pairingId)
        override fun forgetLegacy() = d().forgetLegacy()
    }

    private val late = LateStore()
    val registry = ClientRegistry(late,
        onSeen = { AiNotificationTools.observe(it) },
        onRevoke = { AiNotificationTools.mailbox.revoke(it) },
        onRotate = { AiNotificationTools.mailbox.disconnect(it) })

    /** Binds the token store to the app Context (idempotent) and returns the registry. */
    fun bind(ctx: Context): ClientRegistry = bound(ctx)

    private fun bound(ctx: Context): ClientRegistry {
        if (late.delegate == null) synchronized(late) { if (late.delegate == null) { late.delegate = PrefsStore(ctx.applicationContext ?: ctx); RequiredSkillsSync.start(ctx) } }
        return registry
    }

    val gate: McpActionGate get() = registry.gate

    fun list(ctx: Context): List<ClientRegistry.TokenEntry> = bound(ctx).list()
    fun ensureAtLeastOne(ctx: Context): List<ClientRegistry.TokenEntry> = bound(ctx).ensureAtLeastOne()
    fun add(ctx: Context, name: String): ClientRegistry.TokenEntry = bound(ctx).add(name)
    fun revoke(ctx: Context, id: String) { bound(ctx).revoke(id); OwnerWrite.consent(ctx).revoke(id); GitHubWatchAndroid.reconcileRevocations(ctx) }
    internal fun watchRevocations(ctx:Context):Set<String> { bound(ctx);return (late.delegate as PrefsStore).watchRevocations() }
    internal fun ackWatchRevocations(ctx:Context,ids:Set<String>):Boolean { bound(ctx);return (late.delegate as PrefsStore).ackWatchRevocations(ids) }
    fun freshSecret(id: String): String? = registry.freshSecret(id)
    internal fun <T> withNamed(ctx: Context, token: String, block: (AiPairing) -> T): T? = bound(ctx).withNamed(token, block)
    internal fun rotate(ctx: Context, id: String): ClientRegistry.TokenEntry? = bound(ctx).rotate(id)?.also { OwnerWrite.consent(ctx).revoke(id) }
    fun nameFor(ctx: Context, token: String): String? = bound(ctx).nameFor(token)
    fun isValid(ctx: Context, token: String): Boolean = bound(ctx).isValid(token)
    fun recordActivity(ctx: Context, token: String, initializeClientInfo: JSONObject? = null) = bound(ctx).recordActivity(token, initializeClientInfo)

    fun clientInfoFor(token: String): JSONObject? = registry.clientInfoFor(token)
    fun rememberSessionClient(session: String, info: JSONObject?, claudeId: String?) = registry.rememberSessionClient(session, info, claudeId)
    fun clientInfoForSession(session: String?): JSONObject? = registry.clientInfoForSession(session)
    fun claudeSessionForSession(session: String?): String? = registry.claudeSessionForSession(session)
    fun claudeSessionFor(token: String): String? = registry.claudeSessionFor(token)
    fun rememberClaudeSession(token: String, id: String) = registry.rememberClaudeSession(token, id)
    fun recordRefusal(token: String) = registry.recordRefusal(token)
    fun recordToolCall(token: String) = registry.recordToolCall(token)
    fun markOnloadServed(id: String?): Boolean = registry.markOnloadServed(id)
    fun liveSessions(): List<ClientRegistry.Session> = registry.liveSessions()
    fun sessionsJson(): JSONArray = registry.sessionsJson()
}
