package kr.kivilab.appbot.ui

import android.content.Context
import kr.kivilab.appbot.Distribution
import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlin.concurrent.thread

/**
 * Signed dictation-engine data OTA (Rank15 bank/index + policy JSON): no APK reinstall.
 * Same trust and channel rules as the JS core hot-swap (CoreHost): direct builds only, a pinned
 * release channel, the dedicated APK-owned ECDSA P-256 key shipped in the APK, and no runtime
 * channel override in a release build. All heavy calls run off the main thread
 * ([checkNowAsync] / [kr.kivilab.appbot.DictationEngineOtaWorker]).
 */
internal object DictationEngineOta {
    const val DEFAULT_UPDATE_URL = "https://github.com/kiexpert/wkappbot-sdk/releases/download/dictation-engine-v1"
    const val ENGINE_API = DictationEngineSwap.ENGINE_API
    private const val MANIFEST_CAP = 4096
    private const val SIGNATURE_CAP = DictationEngineSwap.SIGNATURE_CAP
    private const val CONNECT_MS = 8000
    private const val READ_MS = 15000

    /** A non-200 channel response; carries the status code only. */
    class ChannelHttpException(code: Int) : IOException("HTTP $code")

    @Volatile private var lastCheck: JSONObject = JSONObject().put("outcome", "never")
    private val lock = Any()

    private fun remember(r: JSONObject): JSONObject {
        lastCheck = r
        return r
    }

    /** Non-blocking: the channel fetch and swap run on a background thread. */
    fun checkNowAsync(ctx: Context) {
        if (Distribution.PLAY) return
        val appCtx = ctx.applicationContext
        thread(name = "appbot-dictation-engine-check") {
            runCatching { checkNow(appCtx) }
        }
    }

    /** Fetch the signed channel and switch atomically or refuse with the reason; worker thread only. */
    fun checkNow(ctx: Context): JSONObject = synchronized(lock) {
        if (Distribution.PLAY) return remember(DictationEngineSwap.result("disabled", null, Distribution.OTA_OFF_REASON))
        check({ AndroidRecognizerData.open(ctx.applicationContext) }, ::getBytes, ::openStream)
    }

    /**
     * One channel check, free of Android types for JVM tests. The store is opened first: [openStore]
     * returns null when the APK carries no release key, and then neither [fetch] nor [openPayload] runs.
     */
    fun check(
        openStore: () -> RecognizerDataStore?,
        fetch: (url: String, cap: Int) -> ByteArray,
        openPayload: (url: String) -> InputStream,
    ): JSONObject = synchronized(lock) {
        try {
            val store = openStore()
                ?: return remember(DictationEngineSwap.result(
                    "unavailable", null, "the APK carries no recognizer-data release key"))
            store.use {
                val base = DEFAULT_UPDATE_URL.trimEnd('/')
                val manifestBytes = fetch("$base/manifest.bin", MANIFEST_CAP)
                val signature = fetch("$base/manifest.sig", SIGNATURE_CAP)
                remember(DictationEngineSwap.apply(store, manifestBytes, signature,
                    openEntry = { version, kind -> openPayload("$base/v$version-${kind.filename}") }))
            }
        } catch (e: Exception) {
            // Only the error kind: exception messages can carry the channel URL, and status() reports this.
            val kind = if (e is ChannelHttpException) e.message else e.javaClass.simpleName
            remember(DictationEngineSwap.result("error", null, "check failed: $kind"))
        }
    }

    /** Status for diagnostics; never carries keys, URLs or payload bytes. */
    fun status(ctx: Context): JSONObject {
        val state = try {
            AndroidRecognizerData.open(ctx.applicationContext)?.use { it.current() }
        } catch (_: Exception) {
            null
        }
        return JSONObject()
            .put("engineApi", ENGINE_API)
            .put("active", state?.active ?: JSONObject.NULL)
            .put("previous", state?.previous ?: JSONObject.NULL)
            .put("highest", state?.highest ?: JSONObject.NULL)
            .put("lastCheck", lastCheck)
    }

    /** Policy of the active verified bundle on a read-only lease (null when none or the APK default is active). */
    fun activePolicy(ctx: Context): Rank15EnginePolicy? = try {
        AndroidRecognizerData.open(ctx.applicationContext)?.use { store ->
            store.acquire().use { lease ->
                val entry = lease.descriptor(Kind.RANK15_POLICY)
                val file = lease.file(Kind.RANK15_POLICY)
                if (entry == null || file == null) null
                else {
                    val bytes = Files.readAllBytes(file)
                    if (bytes.size.toLong() != entry.size) null else Rank15EnginePolicy.parse(bytes)
                }
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun openStream(url: String): InputStream {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = CONNECT_MS
        c.readTimeout = READ_MS
        val code = try {
            c.responseCode
        } catch (e: IOException) {
            c.disconnect()
            throw e
        }
        if (code != 200) {
            c.disconnect()
            throw ChannelHttpException(code)
        }
        return object : FilterInputStream(c.inputStream) {
            private var closed = false
            override fun close() {
                if (closed) return
                closed = true
                try { super.close() } finally { c.disconnect() }
            }
        }
    }

    private fun getBytes(url: String, cap: Int): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = CONNECT_MS
        c.readTimeout = READ_MS
        try {
            if (c.responseCode != 200) throw ChannelHttpException(c.responseCode)
            return c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > cap) throw IOException("response exceeds $cap bytes")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            c.disconnect()
        }
    }
}
