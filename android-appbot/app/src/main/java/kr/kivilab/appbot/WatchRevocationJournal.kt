package kr.kivilab.appbot

import android.content.SharedPreferences
import org.json.JSONArray

/** Non-secret explicit-revocation journal, written in the same transaction as credential removal. */
internal object WatchRevocationJournal {
    private const val KEY="github_watch_revoked_pairings"
    private val valid=Regex("^[A-Za-z0-9_-]{1,128}$")
    fun pending(p:SharedPreferences):Set<String> = p.getStringSet(KEY,emptySet()).orEmpty().toSet()
    fun mark(p:SharedPreferences,edit:SharedPreferences.Editor,ids:Set<String>):SharedPreferences.Editor =
        edit.putStringSet(KEY,pending(p)+ids)
    fun ack(p:SharedPreferences,ids:Set<String>):Boolean = p.edit().putStringSet(KEY,pending(p)-ids).commit()
    fun pairingIds(rows:JSONArray):Set<String> = (0 until rows.length()).mapNotNull { i ->
        rows.optJSONObject(i)?.optString("pairing_id")?.takeIf(valid::matches)
    }.toSet()
}
