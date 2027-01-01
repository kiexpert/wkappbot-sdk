package kr.kivilab.appbot

import android.content.SharedPreferences
import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The app never erases the owner's GitHub sign-in by itself, whatever GitHub answers: only his disconnect does. */
class OwnerSignInKeptTest {
    private val config = GitHubOwnerAuth.Config("Iv1.test", 11, 22, setOf(1))
    private val token = "ghu_" + "a".repeat(36)
    private val refresh = "ghr_" + "b".repeat(60)
    private val now = 2_000_000_000_000L

    /** An in-memory store; [failures] commits are refused first. */
    private class Store(var failures: Int = 0) : SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        override fun getAll() = values
        override fun getString(key: String, default: String?) = values[key] as String? ?: default
        override fun getStringSet(key: String, default: MutableSet<String>?) = default
        override fun getInt(key: String, default: Int) = values[key] as Int? ?: default
        override fun getLong(key: String, default: Long) = values[key] as Long? ?: default
        override fun getFloat(key: String, default: Float) = default
        override fun getBoolean(key: String, default: Boolean) = values[key] as Boolean? ?: default
        override fun contains(key: String) = key in values
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val changes = mutableListOf<() -> Unit>()
            private fun change(block: () -> Unit) = apply { changes += block }
            override fun putString(key: String, value: String?) = change { values[key] = value }
            override fun putStringSet(key: String, value: MutableSet<String>?) = change { values[key] = value }
            override fun putInt(key: String, value: Int) = change { values[key] = value }
            override fun putLong(key: String, value: Long) = change { values[key] = value }
            override fun putFloat(key: String, value: Float) = change { values[key] = value }
            override fun putBoolean(key: String, value: Boolean) = change { values[key] = value }
            override fun remove(key: String) = change { values.remove(key) }
            override fun clear() = change { values.clear() }
            override fun commit(): Boolean {
                if (failures > 0) { failures--; return false }
                changes.forEach { it() }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private fun signedIn(refreshToken: String = refresh, expires: Long = now - 1, refreshExpires: Long = now + 1) = Store().apply {
        values.putAll(mapOf("token" to token, "githubClient" to config.clientId, "issued" to expires - 28_800_000L,
            "expires" to expires, "refresh" to refreshToken, "refreshExpires" to refreshExpires))
    }

    private fun auth(reply: () -> JSONObject) = GitHubOwnerAuth(config) { reply() }
    private fun renew(store: Store, auth: GitHubOwnerAuth, elapsed: Long = 1_000_000L) =
        OwnerGitWorkspace.renewIfDue(store, config, auth, now, elapsed)

    @Test fun aRefusalKeepsTheStoredSignInAndIsNotAskedAgainAtOnce() {
        val own = "ghr_" + "c".repeat(60)
        val store = signedIn(own)
        val before = LinkedHashMap(store.values)
        var asked = 0
        val refusing = auth { asked++; JSONObject("""{"error":"bad_refresh_token"}""") }
        assertEquals(OwnerGitWorkspace.Renew.REFUSED, renew(store, refusing, 1_000_000L))
        assertEquals(OwnerGitWorkspace.Renew.REFUSED, renew(store, refusing, 1_000_000L + 299_999L))
        assertEquals(1, asked)
        assertEquals(OwnerGitWorkspace.Renew.REFUSED, renew(store, refusing, 1_000_000L + 300_000L))
        assertEquals(2, asked)
        assertEquals(before, store.values)
        assertFalse(store.contains("renewedAt"))
    }

    @Test fun anExpiryALapsedRefreshTimeAndANetworkFaultKeepTheStoredSignIn() {
        for (store in listOf(signedIn(expires = now - 86_400_000L), signedIn(refreshExpires = now - 86_400_000L))) {
            val before = LinkedHashMap(store.values)
            assertEquals(OwnerGitWorkspace.Renew.PENDING, renew(store, auth { throw IOException("down") }))
            assertEquals(before, store.values)
        }
    }

    @Test fun aRenewalWithoutARefreshTokenKeepsTheSavedOne() {
        val store = signedIn()
        val renewed = auth { JSONObject("""{"access_token":"$token","expires_in":28800,"scope":"","token_type":"bearer"}""") }
        assertEquals(OwnerGitWorkspace.Renew.RENEWED, renew(store, renewed))
        assertEquals(refresh, store.values["refresh"])
    }

    @Test fun aRenewalRecordsWhenItSucceededAndAStatusNamesTheRefreshState() {
        val store = signedIn()
        val renewed = auth { JSONObject("""{"access_token":"$token","expires_in":28800,"scope":"","token_type":"bearer",
            "refresh_token":"$refresh","refresh_token_expires_in":15897600}""") }
        assertEquals(OwnerGitWorkspace.Renew.RENEWED, renew(store, renewed, elapsed = 1_000_000L))
        assertEquals(now, store.values["renewedAt"])
        assertEquals(OwnerGitLoginStatus.Refresh.RENEWED, OwnerGitWorkspace.refreshState(true, OwnerGitWorkspace.Renew.RENEWED))
        assertEquals(OwnerGitLoginStatus.Refresh.READY, OwnerGitWorkspace.refreshState(true, OwnerGitWorkspace.Renew.NOT_DUE))
        assertEquals(OwnerGitLoginStatus.Refresh.PENDING, OwnerGitWorkspace.refreshState(true, OwnerGitWorkspace.Renew.PENDING))
        assertEquals(OwnerGitLoginStatus.Refresh.REFUSED, OwnerGitWorkspace.refreshState(true, OwnerGitWorkspace.Renew.REFUSED))
        assertEquals(OwnerGitLoginStatus.Refresh.MISSING, OwnerGitWorkspace.refreshState(false, OwnerGitWorkspace.Renew.NOT_DUE))
        val facts = OwnerGitLoginStatus.facts(OwnerGitLoginStatus.Credential.APP_USER, true, now + 28_800_000L,
            now + 15_897_600_000L, now, OwnerGitLoginStatus.Refresh.RENEWED).toString()
        assertFalse(facts.contains(token) || facts.contains(refresh) || facts.contains("owner/repo"))
    }

    @Test fun aFailedSaveAfterARenewalIsTriedOnceMore() {
        val next = "ghr_" + "d".repeat(60)
        val renewed = auth { JSONObject("""{"access_token":"$token","expires_in":28800,"scope":"","token_type":"bearer",
            "refresh_token":"$next","refresh_token_expires_in":1000}""") }
        val once = signedIn().apply { failures = 1 }
        assertEquals(OwnerGitWorkspace.Renew.RENEWED, renew(once, renewed))
        assertEquals(next, once.values["refresh"])
        assertEquals(OwnerGitWorkspace.Renew.PENDING, renew(signedIn().apply { failures = 2 }, renewed))
        assertFalse(signedIn().apply { failures = 2 }.also { renew(it, renewed) }.contains("renewedAt"))
    }

    @Test fun theOwnersDisconnectStillRemovesBoth() {
        val store = signedIn().apply { values["renewedAt"] = now }
        assertTrue(OwnerGitWorkspace.revoke(store))
        assertFalse(store.contains("token"))
        assertFalse(store.contains("refresh"))
        assertFalse(store.contains("renewedAt"))
    }

    @Test fun onlyRevokeRemovesTheTokenInTheWorkspace() {
        val source = File("src/main/java/kr/kivilab/appbot/OwnerGitWorkspace.kt").readText()
        val start = source.indexOf("    /** The owner's own disconnect")
        val end = source.indexOf("\n\n", start)
        assertTrue(start > 0 && source.substring(start, end).contains("remove(\"token\")"))
        assertFalse(source.removeRange(start, end).contains("remove(\"token\")"))
    }
}
