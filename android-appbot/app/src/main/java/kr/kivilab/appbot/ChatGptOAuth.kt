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
    // Owner order 2026-12-09: a connected AI stays authorized. Access tokens live 365 days (was 1 hour); a refresh token never
    // expires (was 30 days) and only the owner ends it ("ChatGPT 연결 폐기" in Settings). Tokens are stored as hashes in
    // SharedPreferences (durable), never in memory only.
    private const val ACCESS_MS = 31_536_000_000L
    private const val REFRESH_NEVER = Long.MAX_VALUE
    private const val MAX_LIVE_ACCESS = 4
    private val random = SecureRandom()
    private val unpairedPresence = UnpairedToolPresence(android.os.SystemClock::elapsedRealtime)
    private fun now() = System.currentTimeMillis()

    /** Adds one access token to an entry, keeping the newest [MAX_LIVE_ACCESS] unexpired ones (a retry never invalidates the previous answer). */
    private fun withAccess(entry: JSONObject, accessHash: String, exp: Long): JSONObject {
        val kept = ArrayList<JSONObject>()
        val old = entry.optJSONArray("accesses") ?: JSONArray()
        for (i in 0 until old.length()) old.optJSONObject(i)?.let { if (it.optLong("exp") > now()) kept.add(it) }
        kept.add(JSONObject().put("h", accessHash).put("exp", exp))
        val list = JSONArray()
        for (a in kept.takeLast(MAX_LIVE_ACCESS)) list.put(a)
        entry.put("accesses", list)
        entry.remove("access_hash"); entry.remove("access_expires")
        return entry
    }
    /** One phone-side consent per connection (see OAuthApproval). */
    internal val approval = OAuthApproval()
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
            if (item.optLong("expires") > now()) result.put(item)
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
    private fun redirectAllowed(uri: String) = OAuthClientRules.redirectAllowed(uri)
    private fun resourceAllowed(resource: String, base: String) =
        resource == base || resource == "$base/mcp"

    @Synchronized fun generatePairingCode(): String {
        pairing = hex(12) // 96-bit, valid for 5 minutes and 5 attempts
        pairingExpires = System.currentTimeMillis() + 300000L
        attempts = 5
        return pairing!!
    }
    @Synchronized fun liveCode(): String? = pairing?.takeIf { System.currentTimeMillis() < pairingExpires }
    @Synchronized fun pairingSecondsLeft() =
        if (pairing == null) 0L else ((pairingExpires - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
    fun revokeAll(ctx: Context) {
        synchronized(this) {
            pairing = null; attempts = 0
            val p=prefs(ctx); val existing=arr(ctx,TOKENS)
            val ids=WatchRevocationJournal.pairingIds(existing)
            if(!WatchRevocationJournal.mark(p,p.edit().clear(),ids).commit())return
            unpairedPresence.clear()
            ids.forEach(AiNotificationTools.mailbox::revoke)
        }
        GitHubWatchAndroid.reconcileRevocations(ctx)
    }
    @Synchronized internal fun watchRevocations(ctx:Context)=WatchRevocationJournal.pending(prefs(ctx))
    @Synchronized internal fun ackWatchRevocations(ctx:Context,ids:Set<String>)=WatchRevocationJournal.ack(prefs(ctx),ids)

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

    /** Mint the one-time authorization code for an approved request and answer with the redirect (302 + Location). */
    private fun issueCode(ctx: Context, p: Map<String, String>, base: String): Reply {
        val code = hex(32)
        val codes = live(ctx, CODES)
        codes.put(JSONObject().put("hash", hash(code)).put("client_id", p["client_id"])
            .put("redirect_uri", p["redirect_uri"]).put("challenge", p["code_challenge"])
            .put("pairing_id", AiPairing.newId())
            .put("resource", p["resource"]).put("expires", System.currentTimeMillis() + 120000L))
        put(ctx, CODES, codes)
        val redirect = p["redirect_uri"]!! + "?code=" + enc(code) +
            (p["state"]?.let { "&state=" + enc(it) } ?: "") + "&iss=" + enc(base)
        return Reply(302, "", headers = mapOf("Location" to redirect, "Cache-Control" to "no-store"))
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
            if (uris.length() !in 1..4 || !(0 until uris.length()).all { redirectAllowed(uris.optString(it)) }) {
                OAuthClientRules.noteRefused(uris, d.optString("client_name"), System.currentTimeMillis())
                return error(400, "invalid_redirect_uri")
            }
            if (d.optString("token_endpoint_auth_method", "none") != "none")
                return error(400, "invalid_client_metadata")
            val all = arr(ctx, CLIENTS)
            if (all.length() >= 20) return error(429, "registration_limit")
            val id = "appbot_" + hex(16)
            all.put(JSONObject().put("client_id", id).put("redirect_uris", uris)
                .put("client_name", d.optString("client_name").filter { !it.isISOControl() }.trim().take(40)))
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
                val regd = client(ctx, p["client_id"].orEmpty())
                // The checked return address is https for the cloud services and plain http for a loopback callback.
                val host = Regex("^https?://([^/]+)").find(p["redirect_uri"].orEmpty())?.groupValues?.get(1).orEmpty()
                val pend = approval.request(p.filterKeys { it in names }, regd?.optString("client_name").orEmpty(), host)
                if (pend != null) ConsentLauncher.show(ctx, pend.id)
                val waiting = if (pend != null) """<p id="s">Waiting for approval on your phone&hellip; tap <b>Allow</b> on the WKAppBot card and confirm with your screen lock.</p>
<script>const id="${pend.id}";(function poll(){fetch("/authorize/status?id="+id,{cache:"no-store"}).then(r=>r.json()).then(j=>{
if(j.state==="approved"&&j.redirect){location.href=j.redirect}else if(j.state==="pending"){setTimeout(poll,1000)}
else{document.getElementById("s").textContent="This request was "+j.state+". Start the connection again."}}).catch(()=>setTimeout(poll,2000))})()</script>"""
                    else "<p>Another connection request is waiting on the phone. Try again in two minutes.</p>"
                return Reply(200, """<!doctype html><html><head><meta charset="utf-8">
<title>WKAppBot connection</title></head><body>
<h2>Connect to this phone</h2>""" + waiting + """
<details><summary>Use a pairing code instead</summary>
<form method="post" action="/authorize">""" + inputs + """
<label>One-time approval code <input name="owner_code" autocomplete="off" maxlength="24"></label>
<button type="submit">Approve</button></form></details></body></html>""",
                    "text/html; charset=utf-8", mapOf("Cache-Control" to "no-store",
                    "Content-Security-Policy" to "default-src 'none'; script-src 'unsafe-inline'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'"))
            }
            if (!consumePairing(p["owner_code"].orEmpty())) return error(403, "owner_approval_required")
            approval.cancelPending() // approved by code: no consent card may stay in front of the owner
            PairingClip.clear(ctx)
            ConsentLauncher.clear(ctx)
            return issueCode(ctx, p, base)
        }
        if (method == "GET" && path == "/authorize/status") {
            val id = form(query)["id"].orEmpty()
            val st = approval.state(id)
            if (st == OAuthApproval.State.APPROVED) {
                val pend = approval.consume(id) ?: return Reply(200, JSONObject().put("state", "approved").toString(), "application/json", mapOf("Cache-Control" to "no-store"))
                val r = issueCode(ctx, pend.params, base)
                return Reply(200, JSONObject().put("state", "approved").put("redirect", r.headers["Location"].orEmpty()).toString(),
                    "application/json", mapOf("Cache-Control" to "no-store"))
            }
            return Reply(200, JSONObject().put("state", st.name.lowercase()).toString(), "application/json", mapOf("Cache-Control" to "no-store"))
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
            // An authorization code is consumed before any further check: no replay or verifier guessing. A refresh token is
            // NOT consumed: a client whose response was lost, or that retries, must still be able to refresh. (Rotating and
            // consuming it made one lost response permanent: the managed gateway session then stayed on an expired access token.)
            if (!isRefresh) put(ctx, key, remaining)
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
            val issuedAt = now()
            val tokens = live(ctx, TOKENS)
            val refreshOut: String
            if (isRefresh) {
                // Same refresh token (echoed back: the client just proved it holds it), a fresh access token added.
                refreshOut = p["refresh_token"].orEmpty()
                val out = JSONArray()
                for (i in 0 until tokens.length()) {
                    val t = tokens.optJSONObject(i) ?: continue
                    out.put(if (t.optString("client_id") == id && eq(t.optString("refresh_hash"), given))
                        withAccess(t, hash(access), issuedAt + ACCESS_MS).put("expires", REFRESH_NEVER) else t)
                }
                put(ctx, TOKENS, out)
            } else {
                refreshOut = hex(32)
                tokens.put(withAccess(JSONObject().put("client_id", id).put("refresh_hash", hash(refreshOut))
                    .put("resource", resource).put("expires", REFRESH_NEVER)
                    .put("pairing_id", matched.optString("pairing_id"))
                    .put("pairing_label", OAuthClientRules.label(matched.optString("redirect_uri"),
                        client(ctx, id)?.optString("client_name").orEmpty())),
                    hash(access), issuedAt + ACCESS_MS))
                put(ctx, TOKENS, tokens)
            }
            return Reply(200, JSONObject().put("access_token", access).put("refresh_token", refreshOut)
                .put("token_type", "Bearer").put("expires_in", ACCESS_MS / 1000)
                .put("scope", SCOPE).toString(), headers = mapOf("Cache-Control" to "no-store"))
        }
        return null
    }

    /** Never trusts client claims: hash, audience, scope and expiration are checked server side. */
    @Synchronized fun isAccessValid(ctx: Context, token: String, base: String): Boolean =
        accessEntry(ctx, token, base) != null

    /** Pairings of OAuth clients whose grant is live; never their tokens. */
    @Synchronized internal fun pairings(ctx: Context): List<AiPairing> {
        val tokens = live(ctx, TOKENS)
        return (0 until tokens.length()).mapNotNull { i ->
            val t = tokens.optJSONObject(i) ?: return@mapNotNull null
            val id = t.optString("pairing_id").takeIf(AiPairing::validId) ?: return@mapNotNull null
            AiPairing(id, t.optString("pairing_label").ifBlank { "연결된 AI" })
        }.distinctBy { it.id }
    }

    @Synchronized internal fun <T> withPairing(ctx: Context, token: String, base: String, block: (AiPairing) -> T): T? =
        observePairing(ctx, token, base, false, block)

    /**
     * A client the owner already granted tools to (valid access token, scope appbot:control, minted after the owner's OAuth consent)
     * gets its pairing here, at its first use, so ai_recv and the inbox work with no second step. The OAuth consent IS the approval:
     * recorded as approvedBy "oauth-consent" with the OAuth client name. A token that is not valid never gets one.
     */
    @Synchronized private fun adoptPairing(ctx: Context, token: String, base: String): JSONObject? {
        if (!Regex("^[0-9a-f]{64}$").matches(token)) return null
        val given = hash(token)
        val tokens = live(ctx, TOKENS)
        for (i in 0 until tokens.length()) {
            val t = tokens.optJSONObject(i) ?: continue
            if (!resourceAllowed(t.optString("resource"), base) || !holdsAccess(t, given)) continue
            if (!OAuthAutoPair.adopt(t, client(ctx, t.optString("client_id"))?.optString("client_name"))) return t
            put(ctx, TOKENS, tokens)
            return t
        }
        return null
    }

    private fun holdsAccess(t: JSONObject, given: String): Boolean {
        if (t.optLong("access_expires") > now() && eq(given, t.optString("access_hash"))) return true
        val list = t.optJSONArray("accesses") ?: return false
        for (j in 0 until list.length()) {
            val a = list.optJSONObject(j) ?: continue
            if (a.optLong("exp") > now() && eq(given, a.optString("h"))) return true
        }
        return false
    }

    @Synchronized internal fun <T> observePairing(
        ctx: Context, token: String, base: String, toolCall: Boolean, block: (AiPairing) -> T,
    ): T? {
        val entry = accessEntry(ctx, token, base)?.let { if (it.optString("pairing_id").let(AiPairing::validId)) it else adoptPairing(ctx, token, base) ?: it }
            ?: return null
        val pairingId = entry.optString("pairing_id").takeIf(AiPairing::validId)
        if (toolCall) {
            // Stable across MCP sessions and access refresh; never retain or return a bearer.
            entry.optString("refresh_hash").takeIf { it.isNotBlank() }?.let {
                unpairedPresence.record(hash("presence:$it"), pairingId != null)
            }
        }
        return pairingId?.let { block(AiPairing(it, entry.optString("pairing_label").ifBlank { "연결된 AI" })) }
    }

    internal fun unpairedActivity() = unpairedPresence.snapshot()

    private fun accessEntry(ctx: Context, token: String, base: String): JSONObject? {
        if (!Regex("^[0-9a-f]{64}$").matches(token)) return null
        val given = hash(token)
        val tokens = live(ctx, TOKENS)
        for (i in 0 until tokens.length()) {
            val t = tokens.optJSONObject(i) ?: continue
            if (!resourceAllowed(t.optString("resource"), base)) continue
            // Entries written before the long-lived change carry one access_hash/access_expires pair.
            if (t.optLong("access_expires") > now() && eq(given, t.optString("access_hash"))) return t
            val list = t.optJSONArray("accesses") ?: continue
            for (j in 0 until list.length()) {
                val a = list.optJSONObject(j) ?: continue
                if (a.optLong("exp") > now() && eq(given, a.optString("h"))) return t
            }
        }
        return null
    }
}
