package kr.kivilab.appbot

import android.content.Context

/** [AiLifecycle] bound to the app: pairing ids kept in the app's private prefs, validity from the client registry, the version of this build. */
internal object AiLifecycleHost {
    private const val KEY = "ai_lifecycle_pairings"

    private fun lifecycle(ctx: Context): AiLifecycle {
        val app = ctx.applicationContext ?: ctx
        return AiLifecycle(
            AiNotificationTools.mailbox,
            object : AiLifecycle.Store {
                private fun p() = app.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
                override fun read(): String? = p().getString(KEY, null)
                override fun write(json: String?) { p().edit().apply { if (json == null) remove(KEY) else putString(KEY, json) }.commit() }
            },
            BuildConfig.VERSION_NAME,
            { id -> ClientSessions.list(app).any { it.pairingId == id } },
        )
    }

    @Volatile private var instance: AiLifecycle? = null
    private fun of(ctx: Context) = instance ?: synchronized(this) { instance ?: lifecycle(ctx).also { instance = it } }

    /** Graceful stop (update, exit): never throws, never blocks longer than the short bounded wait. */
    fun stopping(ctx: Context, reason: String) { runCatching { of(ctx).onStopping(reason) } }
    fun aborted(ctx: Context) { runCatching { of(ctx).onStopAborted() } }
    fun started(ctx: Context) { runCatching { of(ctx).onStarted() } }
}
