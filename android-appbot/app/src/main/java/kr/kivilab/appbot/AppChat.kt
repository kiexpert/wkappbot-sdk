package kr.kivilab.appbot

import android.content.Context

/**
 * AppBot's own chat bar (owner 2026-12-19): one prompt node that sends to the currently selected connected intelligence, with the sent line and
 * the replies in one feed, newest at the bottom. Android-only for now (core candidate: yes, Windows analogue: the Eye prompt bar).
 */
internal object AppChat {
    /** Set by the MCP service; null while the service is not running. */
    @Volatile var tools: LocalAiTools? = null

    /**
     * The target for the prompt bar: the remembered selection while that session is still connected, otherwise the only connected one, otherwise
     * none (the owner must tap an entry first).
     */
    fun target(selected: LocalAiTools.Peer?, peers: List<LocalAiTools.Peer>): LocalAiTools.Peer? =
        peers.firstOrNull { it.id == selected?.id }
            ?: selected?.let { s -> peers.filter { it.name == s.name }.singleOrNull() } // the same intelligence after it reconnected (new session id)
            ?: peers.singleOrNull()

    private const val PREFS = "appbot_chat"
    private const val KEY = "selected"
    fun remembered(ctx: Context): LocalAiTools.Peer? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)?.split('\n', limit = 2)
            ?.takeIf { it.size == 2 }?.let { LocalAiTools.Peer(it[0], it[1]) }
    fun remember(ctx: Context, peer: LocalAiTools.Peer) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, peer.id + "\n" + peer.name).apply()
}
