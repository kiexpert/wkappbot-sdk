package kr.kivilab.appbot

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Named-tunnel onboarding (kih skill android-appbot-a11y-mcp-app-howto, queued after step 7):
 * the owner pastes a real Cloudflare Zero Trust tunnel token from their own Cloudflare account --
 * a connector credential for THEIR account, not an in-app-generated bearer token -- so it gets a
 * dedicated Android Keystore-backed EncryptedSharedPreferences file, never the plain "appbot"
 * prefs file (readable, if rooted, as plaintext) everything else in this app already uses.
 *
 * Default is unset: [TunnelManager.start] falls back to the existing quick-tunnel path whenever
 * [token] is null or blank, same as before this feature existed. CI never sets this -- it has no
 * real Cloudflare account to test against -- so it always exercises the quick-tunnel path only.
 */
object NamedTunnelPrefs {

    private const val FILE_NAME = "appbot_secure"
    private const val KEY_TOKEN = "named_tunnel_token"
    private const val KEY_ENABLED = "named_tunnel_enabled"

    /**
     * Plain (not encrypted) "appbot" prefs, same as every other on/off preference in this app --
     * a yes/no toggle carries no secret, unlike the token itself. Lets the owner switch back to
     * the quick tunnel without losing (and later having to re-paste) an already-saved token.
     */
    private fun plainPrefs(ctx: Context) = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = plainPrefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        plainPrefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun prefs(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    /** Null or blank means "no named tunnel configured" -- the quick-tunnel path applies. */
    fun token(ctx: Context): String? = prefs(ctx).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun isSet(ctx: Context): Boolean = token(ctx) != null

    /** What [TunnelManager.start] actually uses: a saved token the owner hasn't switched off. */
    fun activeToken(ctx: Context): String? = token(ctx)?.takeIf { isEnabled(ctx) }

    /** A blank value clears it, same as [clear] -- callers never need to special-case an empty paste. */
    fun setToken(ctx: Context, value: String) {
        if (value.isBlank()) {
            clear(ctx)
            return
        }
        prefs(ctx).edit().putString(KEY_TOKEN, value.trim()).apply()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY_TOKEN).apply()
    }
}
