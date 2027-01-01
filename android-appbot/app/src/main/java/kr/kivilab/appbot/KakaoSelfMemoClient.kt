package kr.kivilab.appbot

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Self-chat only; authenticate through a device-owned Kakao Login session, not a tool argument. */
internal class KakaoSelfMemoClient internal constructor(
    private val credentials: () -> String?,
    clientBuilder: OkHttpClient.Builder,
) {
    constructor(credentials: () -> String?) : this(credentials, OkHttpClient.Builder())

    private val client = clientBuilder
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    enum class Status {
        SENT, INVALID_TEXT, INVALID_LINK, LOGIN_REQUIRED, CONSENT_REQUIRED, RATE_LIMITED,
        REJECTED, DELIVERY_UNCONFIRMED,
    }

    /** Blocking; call off the UI thread. Never automatically replay an unconfirmed send. */
    fun send(text: String, link: String? = null): Status {
        if (text.isBlank() || text.codePointCount(0, text.length) > 200 ||
            text.any { it.isISOControl() && it != '\n' && it != '\t' }
        ) return Status.INVALID_TEXT

        val linkFields = JSONObject()
        if (link != null) {
            val url = link.toHttpUrlOrNull()
            if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                return Status.INVALID_LINK
            }
            linkFields.put("web_url", url.toString()).put("mobile_web_url", url.toString())
        }

        val token = credentials()
        if (token.isNullOrEmpty() || token.any { it !in '!'..'~' }) return Status.LOGIN_REQUIRED
        val template = JSONObject().put("object_type", "text").put("text", text).put("link", linkFields)
        val form = FormBody.Builder().add("template_object", template.toString()).build()
        // Also rules out implicit HTTP follow-ups such as 503 with Retry-After: 0.
        val oneShotForm = object : RequestBody() {
            override fun contentType() = form.contentType()
            override fun contentLength() = form.contentLength()
            override fun writeTo(sink: BufferedSink) = form.writeTo(sink)
            override fun isOneShot() = true
        }
        val request = Request.Builder()
            .url("https://kapi.kakao.com/v2/api/talk/memo/default/send")
            .header("Authorization", "Bearer $token")
            .post(oneShotForm)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val cap = 8192L
                val raw = response.peekBody(cap + 1).bytes()
                val json = if (raw.size <= cap) parse(raw.toString(Charsets.UTF_8)) else null
                when {
                    response.code == 200 && json?.opt("result_code") == 0 -> Status.SENT
                    response.code == 200 || response.code in 500..599 -> Status.DELIVERY_UNCONFIRMED
                    response.code == 401 && json?.opt("code") == -401 -> Status.LOGIN_REQUIRED
                    response.code == 403 && json?.opt("code") == -402 -> Status.CONSENT_REQUIRED
                    response.code == 429 -> Status.RATE_LIMITED
                    else -> Status.REJECTED
                }
            }
        } catch (_: IOException) {
            Status.DELIVERY_UNCONFIRMED
        }
    }

    private fun parse(raw: String): JSONObject? = try {
        val tokener = JSONTokener(raw)
        val value = tokener.nextValue() as? JSONObject
        if (tokener.nextClean() == '\u0000') value else null
    } catch (_: JSONException) {
        null
    }
}
