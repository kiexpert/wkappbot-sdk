package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID

internal data class ChatGptHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String
) {
    override fun toString() = "ChatGptHttpRequest($method $url, body=<redacted>)"
}

internal data class ChatGptHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: String
) {
    override fun toString() = "ChatGptHttpResponse($status, body=<redacted>)"
}

internal interface ChatGptLineReader : AutoCloseable {
    fun readLine(): String?
}

internal interface ChatGptNetwork {
    fun request(request: ChatGptHttpRequest): ChatGptHttpResponse
    fun openLines(request: ChatGptHttpRequest): ChatGptLineReader
}

internal class ChatGptToken internal constructor(
    val clientId: String,
    val accessToken: String,
    val refreshToken: String,
    val idToken: String,
    val expiresAtMillis: Long,
    val scopes: Set<String>
) {
    override fun toString() =
        "ChatGptToken(clientId=$clientId, expiresAtMillis=$expiresAtMillis, scopes=$scopes)"
}

internal interface ChatGptTokenStore {
    fun load(): ChatGptToken?
    fun save(token: ChatGptToken)
}

internal data class ChatGptPkce(
    val verifier: String,
    val challenge: String
) {
    override fun toString() = "ChatGptPkce(<redacted>)"
}

internal data class ChatGptCallback(
    val code: String,
    val clientId: String?,
    val state: String
) {
    override fun toString() = "ChatGptCallback(<redacted>)"
}

internal object ChatGptPlanAuth {
    const val AUTHORIZE_URL = "https://auth.openai.com/api/accounts/authorize"
    const val TOKEN_URL = "https://auth.openai.com/api/accounts/oauth/token"
    const val JWKS_URL = "https://auth.openai.com/.well-known/jwks.json"
    const val RESOURCE = "https://api.openai.com/v1"
    const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
    const val REQUIRED_SCOPE = "chatgpt.tokens.use.direct"
    const val SCOPES =
        "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    const val REFRESH_MARGIN_MILLIS = 60_000L

    /** One renewal at a time across the whole app: a refresh token is single-use, so a sector and a usage read must never both spend it. */
    private val RENEW_LOCK = Any()

    /**
     * The single owner of every ChatGPT-plan token renewal (the sector's renew(), the sector's 401 retry and `agent usage`).
     * Takes [RENEW_LOCK], re-reads the store, and only then decides:
     *  - [stale] is the token the caller was using. When the store already holds a different token, another caller renewed it:
     *    that value is returned and nothing is refreshed.
     *  - [force] is a 401 retry (the server refused [stale] while the clock still says valid). Otherwise the token is refreshed
     *    only when it expires within [REFRESH_MARGIN_MILLIS] of [nowMillis].
     * A renewed token is saved before it is returned. Throws when nobody is signed in or the refresh is refused.
     */
    /** Saves a completed browser sign-in under the same lock as [renew], so an in-flight renewal can never overwrite it with the old account. */
    fun saveSignIn(tokens: ChatGptTokenStore, token: ChatGptToken) {
        synchronized(RENEW_LOCK) { tokens.save(token) }
    }

    fun renew(
        network: ChatGptNetwork,
        tokens: ChatGptTokenStore,
        stale: ChatGptToken? = null,
        force: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): ChatGptToken {
        synchronized(RENEW_LOCK) {
            val current = tokens.load() ?: throw IllegalStateException("ChatGPT plan is not signed in")
            if (stale != null && current.accessToken != stale.accessToken) return current
            val nearExpiry = current.expiresAtMillis - nowMillis < REFRESH_MARGIN_MILLIS
            if (!nearExpiry && !force) return current
            val fresh = refresh(network, current)
            tokens.save(fresh)
            return fresh
        }
    }

    fun pkce(random: SecureRandom = SecureRandom()): ChatGptPkce {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return ChatGptPkce(verifier, challenge)
    }

    fun randomValue(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun authorizeUrl(
        port: Int,
        state: String,
        nonce: String,
        pkce: ChatGptPkce,
        clientId: String = DYNAMIC_CLIENT_ID,
        extAgentHostId: String = "urn:uuid:${UUID.randomUUID()}",
        agentNameHint: String? = if (clientId == DYNAMIC_CLIENT_ID) "wkappbot" else null
    ): String {
        val redirect = "http://127.0.0.1:$port/auth/callback"
        val values = linkedMapOf(
            "client_id" to clientId,
            "response_type" to "code",
            "redirect_uri" to redirect,
            "scope" to SCOPES,
            "state" to state,
            "nonce" to nonce,
            "code_challenge" to pkce.challenge,
            "code_challenge_method" to "S256",
            "resource" to RESOURCE,
            "ext_agent_host_id" to extAgentHostId
        )
        if (clientId == DYNAMIC_CLIENT_ID && !agentNameHint.isNullOrBlank()) {
            values["agent_name_hint"] = agentNameHint
        }
        return "$AUTHORIZE_URL?" +
            values.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
    }

    fun parseCallback(
        url: String,
        expectedState: String,
        initialRegistration: Boolean,
        savedClientId: String? = null
    ): Result<ChatGptCallback> {
        val query = url.substringAfter("?", "").substringBefore("#")
        val values = query.split("&")
            .filter { it.isNotEmpty() }
            .associate {
                val pair = it.split("=", limit = 2)
                decode(pair[0]) to decode(pair.getOrElse(1) { "" })
            }
        if (values["state"] != expectedState) {
            return Result.failure(IllegalArgumentException("authorization state was rejected"))
        }
        if (values["error"] != null) {
            return Result.failure(IllegalArgumentException("authorization failed"))
        }
        val code = values["code"]?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalArgumentException("authorization callback has no code"))
        val issued = values["client_id"]?.takeIf {
            it.isNotBlank() && it != DYNAMIC_CLIENT_ID
        }
        if (savedClientId != null && issued != null && issued != savedClientId) {
            return Result.failure(IllegalArgumentException("issued client id changed"))
        }
        if (initialRegistration && issued == null) {
            return Result.failure(IllegalArgumentException("incomplete client registration"))
        }
        return Result.success(ChatGptCallback(code, issued ?: savedClientId, expectedState))
    }

    fun exchange(
        network: ChatGptNetwork,
        callback: ChatGptCallback,
        pkce: ChatGptPkce,
        redirectUri: String,
        jwksText: String,
        expectedNonce: String
    ): ChatGptToken {
        val id = callback.clientId
            ?: throw IllegalArgumentException("incomplete client registration")
        val response = network.request(
            form(
                mapOf(
                    "grant_type" to "authorization_code",
                    "client_id" to id,
                    "code" to callback.code,
                    "code_verifier" to pkce.verifier,
                    "redirect_uri" to redirectUri,
                    "resource" to RESOURCE
                )
            )
        )
        if (response.status !in 200..299) {
            throw IllegalStateException("token exchange failed with status ${response.status}")
        }
        val token = parseToken(response.body, id)
        if (!token.scopes.contains(REQUIRED_SCOPE)) {
            throw IllegalStateException("token response did not grant $REQUIRED_SCOPE")
        }
        validateIdToken(token.idToken, jwksText, id, expectedNonce)
        return token
    }

    fun refresh(network: ChatGptNetwork, token: ChatGptToken): ChatGptToken {
        val response = network.request(
            form(
                mapOf(
                    "grant_type" to "refresh_token",
                    "client_id" to token.clientId,
                    "refresh_token" to token.refreshToken,
                    "resource" to RESOURCE
                )
            )
        )
        if (response.status !in 200..299) {
            throw IllegalStateException("token refresh failed with status ${response.status}")
        }
        return parseToken(response.body, token.clientId, token)
    }

    fun fetchJwks(network: ChatGptNetwork, url: String = JWKS_URL): String {
        val response = network.request(ChatGptHttpRequest("GET", url, emptyMap(), ""))
        if (response.status != 200) {
            throw IllegalStateException("JWKS fetch failed with status ${response.status}")
        }
        return response.body
    }

    fun validateIdToken(
        idToken: String,
        jwksText: String,
        clientId: String,
        nonce: String,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        require(nonce.isNotEmpty()) { "no nonce was saved for this sign-in" }
        val pieces = idToken.split(".")
        require(pieces.size == 3) { "ID token has an invalid shape" }
        val header = JSONObject(String(Base64.getUrlDecoder().decode(pieces[0]), StandardCharsets.UTF_8))
        require(header.optString("alg") == "RS256") { "ID token algorithm was not RS256" }
        val kid = header.optString("kid")
        val key = findKey(JSONObject(jwksText).optJSONArray("keys"), kid)
            ?: throw IllegalArgumentException("ID token signing key was not found")
        val signingInput = "${pieces[0]}.${pieces[1]}".toByteArray(StandardCharsets.US_ASCII)
        val signature = Base64.getUrlDecoder().decode(pieces[2])
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(key)
        verifier.update(signingInput)
        require(verifier.verify(signature)) { "ID token signature was rejected" }

        val claims = JSONObject(String(
            Base64.getUrlDecoder().decode(pieces[1]),
            StandardCharsets.UTF_8
        ))
        require(claims.optString("iss") == "https://auth.openai.com") {
            "ID token issuer was rejected"
        }
        require(audienceMatches(claims.opt("aud"), clientId)) {
            "ID token audience was rejected"
        }
        require(claims.optLong("exp", 0) * 1000 > nowMillis) {
            "ID token expired"
        }
        require(claims.optString("nonce") == nonce) {
            "ID token nonce was rejected"
        }
    }

    private fun findKey(keys: JSONArray?, kid: String): java.security.PublicKey? {
        if (keys == null) {
            return null
        }
        for (index in 0 until keys.length()) {
            val key = keys.optJSONObject(index) ?: continue
            if (key.optString("kid") == kid && key.optString("kty") == "RSA") {
                val modulus = BigInteger(1, Base64.getUrlDecoder().decode(key.optString("n")))
                val exponent = BigInteger(1, Base64.getUrlDecoder().decode(key.optString("e")))
                return KeyFactory.getInstance("RSA")
                    .generatePublic(RSAPublicKeySpec(modulus, exponent))
            }
        }
        return null
    }

    private fun audienceMatches(value: Any?, expected: String): Boolean {
        if (value is String) {
            return value == expected
        }
        if (value is JSONArray) {
            for (index in 0 until value.length()) {
                if (value.optString(index) == expected) {
                    return true
                }
            }
        }
        return false
    }

    private fun form(values: Map<String, String>) = ChatGptHttpRequest(
        "POST",
        TOKEN_URL,
        mapOf("Content-Type" to "application/x-www-form-urlencoded"),
        values.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
    )

    private fun parseToken(
        body: String,
        id: String,
        old: ChatGptToken? = null
    ): ChatGptToken {
        val json = JSONObject(body)
        val access = json.optString("access_token").takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("token response had no access token")
        val refresh = json.optString("refresh_token")
            .ifEmpty { old?.refreshToken ?: throw IllegalStateException("token response had no refresh token") }
        val scopes = json.optString("scope")
            .split(" ")
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { old?.scopes.orEmpty() }
        val idToken = json.optString("id_token")
            .ifEmpty { old?.idToken.orEmpty() }
        val expires = json.optLong("expires_in", 3600)
        return ChatGptToken(
            id,
            access,
            refresh,
            idToken,
            System.currentTimeMillis() + expires * 1000,
            scopes
        )
    }

    private fun encode(value: String) =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun decode(value: String) =
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
}
