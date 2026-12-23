package kr.kivilab.appbot

import java.io.IOException
import java.net.URLDecoder
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.KakaoSelfMemoClient.Status

class KakaoSelfMemoClientTest {
    private class Fixture(var status: Int = 200, var body: String = """{"result_code":0}""") {
        var token: String? = "inert-test-token"
        var calls = 0
        var request: Request? = null
        var oneShot = false
        var wire = ""
        var ioFailure = false
        val client = KakaoSelfMemoClient({ token }, OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            calls++
            request = chain.request()
            val form = request!!.body!!
            oneShot = form.isOneShot()
            wire = Buffer().also { form.writeTo(it) }.readUtf8()
            if (ioFailure) throw IOException("synthetic")
            Response.Builder().request(request!!).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(body.toResponseBody()).build()
        }))
        fun payload() = JSONObject(URLDecoder.decode(wire.substringAfter("template_object="), "UTF-8"))
    }

    @Test fun preparesOnlyTheOfficialSelfChatPost() {
        val f = Fixture()
        val text = "안녕하세요 & += 🤝\n메모"
        assertEquals(Status.SENT, f.client.send(text, "https://example.org/a?b=c&d=e"))
        val request = f.request!!
        assertEquals("POST", request.method)
        assertEquals("https://kapi.kakao.com/v2/api/talk/memo/default/send", request.url.toString())
        assertEquals("Bearer inert-test-token", request.header("Authorization"))
        assertEquals("application/x-www-form-urlencoded", request.body!!.contentType().toString())
        assertTrue(f.oneShot)
        val p = f.payload()
        assertEquals(setOf("object_type", "text", "link"), p.keys().asSequence().toSet())
        assertEquals("text", p.getString("object_type"))
        assertEquals(text, p.getString("text"))
        assertEquals("https://example.org/a?b=c&d=e", p.getJSONObject("link").getString("mobile_web_url"))
        assertEquals(1, f.calls)
    }

    @Test fun allowsPlainMemoAndRejectsInvalidInputWithoutNetwork() {
        val f = Fixture()
        assertEquals(Status.INVALID_TEXT, f.client.send(" "))
        assertEquals(Status.INVALID_TEXT, f.client.send("😀".repeat(201)))
        assertEquals(Status.INVALID_LINK, f.client.send("메모", "http://example.org"))
        assertEquals(Status.INVALID_LINK, f.client.send("메모", "https://a:b@example.org"))
        assertEquals(0, f.calls)
        assertEquals(Status.SENT, f.client.send("😀".repeat(200)))
        assertEquals(0, f.payload().getJSONObject("link").length())
    }

    @Test fun mapsLoginConsentAndQuotaWithoutBlindReplay() {
        val f = Fixture()
        f.token = null
        assertEquals(Status.LOGIN_REQUIRED, f.client.send("memo"))
        assertEquals(0, f.calls)
        f.token = "inert-test-token"
        f.status = 401
        f.body = """{"code":-401}"""
        assertEquals(Status.LOGIN_REQUIRED, f.client.send("memo"))
        f.status = 403
        f.body = """{"code":-402}"""
        assertEquals(Status.CONSENT_REQUIRED, f.client.send("memo"))
        f.status = 429
        assertEquals(Status.RATE_LIMITED, f.client.send("memo"))
        f.status = 302
        assertEquals(Status.REJECTED, f.client.send("memo"))
        assertEquals(4, f.calls)
    }

    @Test fun malformedOrAmbiguousDeliveryIsNotSuccess() {
        val f = Fixture()
        for (body in listOf("bad", """{"result_code":"0"}""", """{"result_code":1}""", """{"result_code":0} garbage""", " ".repeat(8193))) {
            f.body = body
            assertEquals(Status.DELIVERY_UNCONFIRMED, f.client.send("memo"))
        }
        f.status = 503
        assertEquals(Status.DELIVERY_UNCONFIRMED, f.client.send("memo"))
        f.ioFailure = true
        assertEquals(Status.DELIVERY_UNCONFIRMED, f.client.send("memo"))
        assertEquals(7, f.calls)
    }
}
