package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class ChatGptPlanTest {
    @Test
    fun authorizeUrlContainsContract() {
        val pkce = ChatGptPlanAuth.pkce()
        val url = ChatGptPlanAuth.authorizeUrl(
            4312,
            "state",
            "nonce",
            pkce,
            extAgentHostId = "urn:uuid:fixed",
            agentNameHint = "appbot"
        )
        assertTrue(url.startsWith(ChatGptPlanAuth.AUTHORIZE_URL))
        assertTrue(url.contains("client_id=dynamic_agent_client"))
        assertTrue(url.contains("ext_agent_host_id=urn%3Auuid%3Afixed"))
        assertTrue(url.contains("agent_name_hint=appbot"))
        assertTrue(url.contains("resource=https%3A%2F%2Fapi.openai.com%2Fv1"))
    }

    @Test
    fun callbackKeepsSavedClientAndRejectsChangedClient() {
        val noId = ChatGptPlanAuth.parseCallback(
            "http://127.0.0.1/auth/callback?code=x&state=yes",
            "yes",
            false,
            "issued"
        ).getOrThrow()
        assertEquals("issued", noId.clientId)
        assertTrue(
            ChatGptPlanAuth.parseCallback(
                "http://127.0.0.1/auth/callback?code=x&state=yes&client_id=other",
                "yes",
                false,
                "issued"
            ).isFailure
        )
    }

    @Test
    fun bodyUsesNamespaceToolAndOnlyOutputItemsBecomeCalls() {
        val body = ChatGptResponses.body(emptyList(), "model-a")
        val json = JSONObject(body)
        val tool = json.getJSONArray("tools").getJSONObject(0)
        assertEquals("namespace", tool.getString("type"))
        assertEquals("wkappbot", tool.getString("name"))
        assertEquals("run_command", tool.getJSONArray("tools").getJSONObject(0).getString("name"))

        val reader = Lines(
            listOf(
                "data: {\"type\":\"response.function_call_arguments.done\",\"item_id\":\"wrong\"}",
                "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"call-1\",\"name\":\"run_command\",\"arguments\":\"{\\\"argv\\\":[\\\"status\\\"]}\"}}",
                "data: {\"type\":\"response.completed\"}"
            )
        )
        val result = ChatGptResponses.read(reader)
        assertEquals(1, result.calls.size)
        assertEquals("call-1", result.calls.single().callId)
    }

    @Test
    fun tokenExchangeSendsResourceAndRequiresDirectScope() {
        val network = exchange(idToken())
        assertTrue(network.requests.single().body.contains("resource=https%3A%2F%2Fapi.openai.com%2Fv1"))
    }

    @Test
    fun missingDirectScopeFailsClearly() {
        val error = runCatching { exchange(idToken(), scope = "openid") }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("chatgpt.tokens.use.direct"))
    }

    @Test
    fun tokenAndRequestToStringDoNotContainSecrets() {
        val token = ChatGptToken("id", "access-secret", "refresh-secret", "id-secret", 1, emptySet())
        assertFalse(token.toString().contains("secret"))
        assertFalse(
            ChatGptHttpRequest("POST", "u", emptyMap(), "access-secret")
                .toString()
                .contains("secret")
        )
        assertFalse(ChatGptCallback("code-secret", "id", "state").toString().contains("secret"))
        assertFalse(ChatGptPkce("verifier-secret", "c").toString().contains("secret"))
    }

    @Test
    fun streamRequiresCompletionAndReportsEventCode() {
        try {
            ChatGptResponses.read(Lines(listOf("data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}")))
            assertTrue(false)
        } catch (error: IllegalStateException) {
            assertTrue(error.message!!.contains("response.completed"))
        }
        try {
            ChatGptResponses.read(
                Lines(listOf("data: {\"type\":\"response.failed\",\"code\":\"quota\"}"))
            )
            assertTrue(false)
        } catch (error: IllegalStateException) {
            assertEquals("response.failed: quota", error.message)
        }
    }

    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun jwks(): String {
        val key = keys.public as RSAPublicKey
        return "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"k\",\"n\":\"${b64(key.modulus.toByteArray())}\"," +
            "\"e\":\"${b64(key.publicExponent.toByteArray())}\"}]}"
    }

    private fun idToken(change: JSONObject.() -> Unit = {}): String {
        val claims = JSONObject().put("iss", "https://auth.openai.com").put("aud", "issued").put("nonce", "nonce")
            .put("exp", System.currentTimeMillis() / 1000 + 600).apply(change)
        val signed = b64("{\"alg\":\"RS256\",\"kid\":\"k\"}".toByteArray()) + "." + b64(claims.toString().toByteArray())
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keys.private)
            update(signed.toByteArray())
        }.sign()
        return "$signed.${b64(signature)}"
    }

    private fun exchange(idToken: String, scope: String = "openid chatgpt.tokens.use.direct", nonce: String = "nonce"): FakeNetwork {
        val body = JSONObject().put("access_token", "a").put("refresh_token", "r").put("scope", scope)
            .put("expires_in", 3600).put("id_token", idToken)
        val network = FakeNetwork(listOf(ChatGptHttpResponse(200, emptyMap(), body.toString())))
        ChatGptPlanAuth.exchange(network, ChatGptCallback("code", "issued", "state"), ChatGptPlanAuth.pkce(),
            "http://127.0.0.1/auth/callback", jwks(), nonce)
        return network
    }

    @Test
    fun everyBrokenIdentityTokenIsRefused() {
        exchange(idToken())
        val good = idToken()
        val other = b64(JSONObject().put("iss", "https://auth.openai.com").put("aud", "issued").put("nonce", "nonce")
            .put("exp", 9999999999).toString().toByteArray())
        val broken = mapOf(
            "missing" to "",
            "issuer" to idToken { put("iss", "https://example.com") },
            "audience" to idToken { put("aud", "someone") },
            "expired" to idToken { put("exp", 1) },
            "nonce" to idToken { put("nonce", "old") },
            "changed claims" to good.split(".").let { "${it[0]}.$other.${it[2]}" }
        )
        for ((name, token) in broken) {
            assertTrue(name, runCatching { exchange(token) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { exchange(idToken { put("nonce", "") }, nonce = "") }.isFailure)
    }

    @Test
    fun theModelListIsAskedWithTheTokenAndReadsVisibleSlugs() {
        val network = FakeNetwork(listOf(ChatGptHttpResponse(200, emptyMap(),
            "{\"models\":[{\"slug\":\"hidden\",\"visibility\":\"hide\"},{\"slug\":\"shown\",\"visibility\":\"list\"}]}")))
        assertEquals("shown", ChatGptResponses.firstListedModel(network, "access"))
        assertEquals("Bearer access", network.requests.single().headers["Authorization"])
    }

    @Test
    fun aLimitReachedAfterTheStreamBeganIsNamed() {
        val line = "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"subscription_sharing_usage_limit_exceeded\"}}}"
        val error = runCatching { ChatGptResponses.read(Lines(listOf(line))) }.exceptionOrNull()
        assertEquals("response.failed: subscription_sharing_usage_limit_exceeded", error!!.message)
    }

    @Test
    fun theSameCallSentTwiceIsKeptOnce() {
        val item = "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"c\",\"name\":\"run_command\",\"arguments\":\"{}\"}}"
        val result = ChatGptResponses.read(Lines(listOf(item, item, "data: {\"type\":\"response.completed\"}")))
        assertEquals(1, result.calls.size)
        assertEquals(1, result.outputItems.size)
    }

    private class Lines(private val values: List<String>) : ChatGptLineReader {
        private var index = 0
        override fun readLine() = values.getOrNull(index++)
        override fun close() {}
    }

    private class FakeNetwork(
        responses: List<ChatGptHttpResponse>
    ) : ChatGptSectorNetwork {
        private val responses = responses.toMutableList()
        val requests = ArrayList<ChatGptHttpRequest>()

        override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
            requests += request
            return responses.removeAt(0)
        }

        override fun openLines(request: ChatGptHttpRequest): ChatGptStatusLineReader {
            requests += request
            val response = responses.removeAt(0)
            return StatusLines(response.status, response.body.lines())
        }
    }

    private class StatusLines(
        override val status: Int,
        private val values: List<String>
    ) : ChatGptStatusLineReader {
        private var index = 0
        override fun readLine() = values.getOrNull(index++)
        override fun close() {}
    }
}
