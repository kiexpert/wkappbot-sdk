package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

/** state: valid | expired | invalid | none | unavailable. [until] is the end of the paid month (epoch ms) when known. */
data class LicenseStatus(val state: String, val until: Long? = null, val reason: String = "") {
    fun json(source: String): JSONObject = JSONObject().put("source", source).put("state", state).put("until", until ?: JSONObject.NULL).put("reason", reason)
}

/**
 * Monthly licence, about 10 USD (owner decision). Two sources, one answer:
 *  - direct build: a signed licence KEY the owner buys on the web, verified OFFLINE against the licence public key shipped in the APK
 *    (assets/license-pubkey.txt, empty until the owner publishes one). key = base64url(payload JSON) "." base64url(DER ECDSA P-256 signature over the
 *    payload bytes); payload {"sub": "...", "exp": epoch ms, "plan": "monthly"}. No network, no account, nothing leaves the phone.
 *  - Play build: a Play Billing subscription (src/play PlayBillingLicense, linked only into that build type).
 * The status is REPORTED (core_status.license); this change does not enforce it, since turning enforcement on is a product decision.
 */
object LicenseKey {
    private val b64 = Base64.getUrlDecoder()

    fun verify(key: String, nowMs: Long, keys: List<PublicKey>): LicenseStatus {
        val k = key.trim()
        if (k.isEmpty()) return LicenseStatus("none")
        val parts = k.split('.')
        if (parts.size != 2) return LicenseStatus("invalid", reason = "not payload.signature")
        val payload = runCatching { b64.decode(parts[0]) }.getOrNull() ?: return LicenseStatus("invalid", reason = "payload is not base64url")
        val sig = runCatching { b64.decode(parts[1]) }.getOrNull() ?: return LicenseStatus("invalid", reason = "signature is not base64url")
        if (keys.isEmpty()) return LicenseStatus("invalid", reason = "no licence public key in this build")
        val signed = keys.any { pk -> runCatching { Signature.getInstance("SHA256withECDSA").run { initVerify(pk); update(payload); verify(sig) } }.getOrDefault(false) }
        if (!signed) return LicenseStatus("invalid", reason = "signature does not match the licence key")
        val o = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return LicenseStatus("invalid", reason = "payload is not JSON")
        if (o.optString("plan") != "monthly") return LicenseStatus("invalid", reason = "unknown plan")
        val exp = o.optLong("exp", 0)
        return if (exp > nowMs) LicenseStatus("valid", exp) else LicenseStatus("expired", exp, "the paid month ended")
    }
}

object License {
    private const val PREF_KEY = "license_key"

    fun setKey(ctx: Context, key: String) { ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putString(PREF_KEY, key.trim()).apply() }

    /** The status of this build's licence source, for core_status. Never throws. */
    fun status(ctx: Context): JSONObject = runCatching {
        if (Distribution.PLAY) {
            // PlayBillingLicense exists only in the play build type; reflection keeps the main source set free of the Billing dependency
            val c = Class.forName("kr.kivilab.appbot.PlayBillingLicense")
            c.getMethod("status", Context::class.java).invoke(c.getField("INSTANCE").get(null), ctx) as JSONObject
        } else {
            val keys = licenseKeys(ctx)
            LicenseKey.verify(ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getString(PREF_KEY, "").orEmpty(), System.currentTimeMillis(), keys).json("signed-key")
        }
    }.getOrElse { LicenseStatus("unavailable", reason = it.javaClass.simpleName).json(if (Distribution.PLAY) "play-billing" else "signed-key") }

    private fun licenseKeys(ctx: Context): List<PublicKey> = runCatching {
        val b64 = ctx.assets.open("license-pubkey.txt").use { it.readBytes() }.toString(Charsets.UTF_8).trim()
        if (b64.isEmpty()) emptyList() else listOf(java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(Base64.getMimeDecoder().decode(b64))))
    }.getOrDefault(emptyList())
}
