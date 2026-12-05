package kr.kivilab.appbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Private phone-bound OAuth authorization server for ChatGPT MCP.
 * RFC 9728 discovery, RFC 7591 DCR (ChatGPT redirects only), PKCE-S256,
 * one-time owner pairing, audience-bound opaque tokens, rotating refresh tokens.
 * Secrets are never written to logs or GitHub. Persistent entries contain hashes only.
 */
object ChatGptOAuth {
    data class Reply(val status: Int, val body: String, val type: String = "application/json",
                     val headers: Map<String, String> = emptyMap())
    private const val PREF = "appbot_chatgpt_oauth"
    private const val CLIENTS = "clients"
    private const val CODES = "codes"
    private const val TOKENS = "tokens"
    private const val SCOPE = "appbot:control"
    private const val ACCESS_MS = 3600000L
    private const val REFRESH_MS = 2592000000L
    private val random = SecureRandom()
    private var pairing: String? = null
    private var pairingExpires = 0L
    private var attempts = 0

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    private fun hex(count: Int) = ByteArray(count).also { random.nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun eq(a: String, b: String) = MessageDigest.isEqual(
        a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))
    private fun arr(ctx: Context, key: String) =
        try { JSONArray(prefs(ctx).getString(key, "[]")) } catch (_: Exception) { JSONArray() }
    private fun put(ctx: Context, key: String, data: JSONArray) {
        prefs(ctx).edit().putString(key, data.toString()).commit()
    }
    private fun live(ctx: Context, key: String): JSONArray {
        val result = JSONArray()
        val items = arr(ctx, key)
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optLong("expires") > System.currentTimeMillis()) result.put(item)
        }
        return result
    }
    private fun error(code: Int, id: String) = Reply(code, JSONObject().put("error", id).toString(),
        headers = mapOf("Cache-Control" to "no-store"))
    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
    private fun decode(v: String) = URLDecoder.decode(v, "UTF-8")
    private fun form(raw: String): Map<String, String> {
        if (raw.length > 16384) return emptyMap()
        return raw.split("&").filter { it.isNotBlank() }.associate {
            val p = it.split("=", limit = 2)
            decode(p[0]) to decode(p.getOrElse(1) { "" })
        }
    }
    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
    private fun redirectAllowed(uri: String) =
        uri == "https://claude.ai/api/mcp/auth_callback" ||
        uri == "https://claude.com/api/mcp/auth_callback" ||
        uri == "https://chatgpt.com/connector_platform_oauth_redirect" ||
        Regex("^https://chatgpt[.]com/connector/oauth/[A-Za-z0-9_-]{8,160}$").matches(uri)
    private fun resourceAllowed(resource: String, base: String) =
        resource == base || resource == "$base/mcp"

    @Synchronized fun generatePairingCode(): String {
        pairing = hex(12) // 96-bit, valid for 5 minutes and 5 attempts
        pairingExpires = System.currentTimeMillis() + 300000L
        attempts = 5
        return pairing!!
    }
    @Synchronized fun pairingSecondsLeft() =
        if (pairing == null) 0L else ((pairingExpires - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
    @Synchronized fun revokeAll(ctx: Context) {
        pairing = null
        attempts = 0
        prefs(ctx).edit().clear().commit()
    }
    private fun consumePairing(value: String): Boolean {
        if (pairing == null || System.currentTimeMillis() >= pairingExpires || attempts <= 0) return false
        attempts--
        val valid = eq(hash(pairing!!), hash(value.trim().lowercase()))
        if (valid || attempts <= 0) pairing = null
        return valid
    }
    private fun client(ctx: Context, id: String): JSONObject? {
        val all = arr(ctx, CLIENTS)
        for (i in 0 until all.length()) {
            val item = all.optJSONObject(i) ?: continue
            if (item.optString("client_id") == id) return item
        }
        return null
    }
    private fun checkAuthorization(ctx: Context, p: Map<String, String>, base: String): String? {
        val registered = client(ctx, p["client_id"].orEmpty()) ?: return "invalid_client"
        val uri = p["redirect_uri"].orEmpty()
        val uris = registered.optJSONArray("redirect_uris") ?: return "invalid_client"
        if (!redirectAllowed(uri) || !(0 until uris.length()).any { uris.optString(it) == uri })
            return "invalid_redirect_uri"
        if (p["response_type"] != "code" || p["code_challenge_method"] != "S256" ||
            !Regex("^[A-Za-z0-9_-]{43}$").matches(p["code_challenge"].orEmpty()))
            return "invalid_request"
        if (!resourceAllowed(p["resource"].orEmpty(), base)) return "invalid_target"
        if (p["scope"].orEmpty().split(" ").any { it.isNotEmpty() && it != SCOPE && it != "offline_access" })
            return "invalid_scope"
        return null
    }

    @Synchronized fun route(ctx: Context, method: String, path: String,
                            query: String, body: String, base: String): Reply? {
        if (method == "GET" && path in setOf("/.well-known/oauth-protected-resource",
                                            "/.well-known/oauth-protected-resource/mcp")) {
            return Reply(200, JSONObject().put("resource", "$base/mcp")
                .put("authorization_servers", JSONArray().put(base))
                .put("scopes_supported", JSONArray().put(SCOPE)).toString())
        }
        if (method == "GET" && path == "/.well-known/oauth-authorization-server") {
            return Reply(200, JSONObject().put("issuer", base)
                .put("authorization_endpoint", "$base/authorize")
                .put("token_endpoint", "$base/token")
                .put("registration_endpoint", "$base/register")
                .put("response_types_supported", JSONArray().put("code"))
                .put("grant_types_supported", JSONArray().put("authorization_code").put("refresh_token"))
                .put("code_challenge_methods_supported", JSONArray().put("S256"))
                .put("token_endpoint_auth_methods_supported", JSONArray().put("none"))
                .put("authorization_response_iss_parameter_supported", true)
                .put("scopes_supported", JSONArray().put(SCOPE).put("offline_access")).toString())
        }
        if (method == "POST" && path == "/register") {
            val d = try { JSONObject(body) } catch (_: Exception) { return error(400, "invalid_client_metadata") }
            val uris = d.optJSONArray("redirect_uris") ?: return error(400, "invalid_redirect_uri")
            if (uris.length() !in 1..4 || !(0 until uris.length()).all { redirectAllowed(uris.optString(it)) })
                return error(400, "invalid_redirect_uri")
            if (d.optString("token_endpoint_auth_method", "none") != "none")
                return error(400, "invalid_client_metadata")
            val all = arr(ctx, CLIENTS)
            if (all.length() >= 20) return error(429, "registration_limit")
            val id = "appbot_" + hex(16)
            all.put(JSONObject().put("client_id", id).put("redirect_uris", uris))
            put(ctx, CLIENTS, all)
            return Reply(201, JSONObject().put("client_id", id).put("redirect_uris", uris)
                .put("client_id_issued_at", System.currentTimeMillis() / 1000)
                .put("token_endpoint_auth_method", "none")
                .put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
                .put("response_types", JSONArray().put("code")).toString())
        }
        if (path == "/authorize" && method in setOf("GET", "POST")) {
            val p = try { form(if (method == "GET") query else body) }
                catch (_: Exception) { return error(400, "invalid_request") }
            val err = checkAuthorization(ctx, p, base)
            if (err != null) return error(400, err)
            if (method == "GET") {
                val names = setOf("client_id", "redirect_uri", "response_type",
                    "code_challenge", "code_challenge_method", "resource", "state", "scope")
                val inputs = p.filterKeys { it in names }.entries.joinToString("\n") {
                    "<input type=\"hidden\" name=\"" + escape(it.key) + "\" value=\"" + escape(it.value) + "\">"
                }
                return Reply(200, """<!doctype html><html><head><meta charset="utf-8">
<title>WKAppBot ChatGPT connection</title></head><body>
<h2>Approve ChatGPT access to this phone</h2>
<p>On your phone open WKAppBot Settings, generate a ChatGPT pairing code and enter it here.
This connection allows screen reading, taps and text input. Only approve your own request.</p>
<form method="post" action="/authorize">""" + inputs + """
<label>One-time approval code <input name="owner_code" autocomplete="off" required maxlength="24"></label>
<button type="submit">Approve</button></form></body></html>""",
                    "text/html; charset=utf-8", mapOf("Cache-Control" to "no-store",
                    "Content-Security-Policy" to "default-src 'none'; form-action 'self'; frame-ancestors 'none'"))
            }
            if (!consumePairing(p["owner_code"].orEmpty())) return error(403, "owner_approval_required")
            val code = hex(32)
            val codes = live(ctx, CODES)
            codes.put(JSONObject().put("hash", hash(code)).put("client_id", p["client_id"])
                .put("redirect_uri", p["redirect_uri"]).put("challenge", p["code_challenge"])
                .put("resource", p["resource"]).put("expires", System.currentTimeMillis() + 120000L))
            put(ctx, CODES, codes)
            val redirect = p["redirect_uri"]!! + "?code=" + enc(code) +
                (p["state"]?.let { "&state=" + enc(it) } ?: "") + "&iss=" + enc(base)
            return Reply(302, "", headers = mapOf("Location" to redirect, "Cache-Control" to "no-store"))
        }
        if (method == "POST" && path == "/token") {
            val p = try { form(body) } catch (_: Exception) { return error(400, "invalid_request") }
            val id = p["client_id"].orEmpty()
            if (client(ctx, id) == null) return error(401, "invalid_client")
            val grant = p["grant_type"]
            if (grant != "authorization_code" && grant != "refresh_token")
                return error(400, "unsupported_grant_type")
            val isRefresh = grant == "refresh_token"
            val key = if (isRefresh) TOKENS else CODES
            val given = hash(if (isRefresh) p["refresh_token"].orEmpty() else p["code"].orEmpty())
            val all = live(ctx, key)
            val remaining = JSONArray()
            var matched: JSONObject? = null
            for (i in 0 until all.length()) {
                val item = all.optJSONObject(i) ?: continue
                val keyHash = item.optString(if (isRefresh) "refresh_hash" else "hash")
                if (item.optString("client_id") == id && eq(keyHash, given)) matched = item
                else remaining.put(item)
            }
            if (matched == null) return error(400, "invalid_grant")
            // Consume code/refresh token before any further checks: no replay or verifier guessing.
            put(ctx, key, remaining)
            val resource = p["resource"].orEmpty()
            if (resource != matched.optString("resource") || !resourceAllowed(resource, base))
                return error(400, "invalid_grant")
            if (!isRefresh) {
                val verifier = p["code_verifier"].orEmpty()
                if (!Regex("^[A-Za-z0-9._~-]{43,128}$").matches(verifier) ||
                    p["redirect_uri"] != matched.optString("redirect_uri"))
                    return error(400, "invalid_grant")
                val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))
                if (!eq(challenge, matched.optString("challenge"))) return error(400, "invalid_grant")
            }
            val access = hex(32)
            val refresh = hex(32)
            val tokens = live(ctx, TOKENS)
            tokens.put(JSONObject().put("client_id", id).put("access_hash", hash(access))
                .put("refresh_hash", hash(refresh)).put("resource", resource)
                .put("access_expires", System.currentTimeMillis() + ACCESS_MS)
                .put("expires", System.currentTimeMillis() + REFRESH_MS))
            put(ctx, TOKENS, tokens)
            return Reply(200, JSONObject().put("access_token", access).put("refresh_token", refresh)
                .put("token_type", "Bearer").put("expires_in", ACCESS_MS / 1000)
                .put("scope", SCOPE).toString(), headers = mapOf("Cache-Control" to "no-store"))
        }
        return null
    }

    /** Never trusts client claims: hash, audience, scope and expiration are checked server side. */
    @Synchronized fun isAccessValid(ctx: Context, token: String, base: String): Boolean {
        if (!Regex("^[0-9a-f]{64}$").matches(token)) return false
        val given = hash(token)
        val tokens = live(ctx, TOKENS)
        for (i in 0 until tokens.length()) {
            val t = tokens.optJSONObject(i) ?: continue
            if (t.optLong("access_expires") > System.currentTimeMillis() &&
                resourceAllowed(t.optString("resource"), base) &&
                eq(given, t.optString("access_hash"))) return true
        }
        return false
    }
}
