package kr.kivilab.appbot

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Owner-generated 256-bit identity, encrypted using Android Keystore. Never commit the key.
 * Copy it ONCE to the private GitHub Actions APPBOT_DEVICE_KEY secret to authorize this phone. */
object DeviceBridgeKeys {
    private const val PREFS = "appbot_bridge_secure"
    private const val KEY = "device_bridge_key"
    @Volatile private var cachedKey: String? = null
    @Volatile private var cachedId: String? = null
    private fun prefs(ctx: Context) = EncryptedSharedPreferences.create(
        ctx, PREFS, MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    @Synchronized fun key(ctx: Context): String {
        cachedKey?.let { return it }
        val p = prefs(ctx)
        val current = p.getString(KEY, null)
        if (current != null && Regex("^[0-9a-f]{64}$").matches(current)) {
            cachedKey = current
            return current
        }
        val random = ByteArray(32)
        SecureRandom().nextBytes(random)
        val generated = random.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        check(p.edit().putString(KEY, generated).commit())
        cachedKey = generated
        return generated
    }
    @Synchronized fun id(ctx: Context): String {
        cachedId?.let { return it }
        val result = MessageDigest.getInstance("SHA-256")
            .digest(key(ctx).toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        cachedId = result
        return result
    }
}

/** Explicit user opt-in. Outgoing TLS WebSocket; no named tunnel, inbound port or automatic
 * remote activation on process restart. Existing local McpServer owns OAuth and all tool calls. */
object DeviceBridge {
    // Owner consent survives a same-package, same-signer APK replacement.
    // Never infer consent from a working device key or an OAuth session.
    private const val PREFS = "appbot_device_bridge"
    private const val KEY_OWNER_ENABLED = "owner_enabled"

    fun ownerEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_OWNER_ENABLED, false)

    fun setOwnerEnabled(ctx: Context, enabled: Boolean) {
        check(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_OWNER_ENABLED, enabled).commit())
    }

    private const val ENDPOINT = "wss://wkappbot-mcp.kiexpert.workers.dev/device/connect"
    private const val ISSUER = "https://wkappbot-mcp.kiexpert.workers.dev"
    private const val MAX_BODY = 1_048_576
    internal val routes = setOf("/mcp", "/.well-known/oauth-protected-resource",
        "/.well-known/oauth-protected-resource/mcp",
        "/.well-known/oauth-authorization-server", "/register", "/authorize", "/authorize/status", "/token")
    private val concurrent = AtomicInteger(0)
    private val client = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS).build()
    @Volatile var state: String = "OFF"
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile private var enabled = false
    @Volatile private var currentSocket: WebSocket? = null
    @Volatile private var generation = 0
    @Volatile internal var watchSyncState = "not_synced"
        private set
    private data class WatchSync(val socket: WebSocket, val epoch: String, val revision: Long, val nonce: String)
    private data class WatchHello(val socket: WebSocket, val nonce: String)
    private var watchEpoch:String?=null
    private var watchHello:WatchHello?=null
    private var watchSync: WatchSync? = null
    private var watchTimeout:java.util.concurrent.ScheduledFuture<*>?=null
    private val watchTimers=java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"watch-ack").apply{isDaemon=true} }

    /** Owner-authorized registry snapshot over the existing device-authenticated socket. */
    @Synchronized internal fun notifyWatchesChanged(ctx: Context) {
        if(watchEpoch!=null)sendWatchSnapshot(ctx,0) else if(watchHello==null)sendWatchHello(ctx,0)
    }

    private fun resetWatchSync() {
        watchEpoch=null;watchHello=null;watchSync=null;watchTimeout?.cancel(false);watchSyncState="not_synced"
    }

    @Synchronized private fun sendWatchHello(ctx:Context, attempt:Int) {
        val socket=currentSocket?:return
        if(!enabled||state!="CONNECTED")return
        val exact=WatchHello(socket,java.util.UUID.randomUUID().toString())
        watchTimeout?.cancel(false);watchHello=exact;watchSyncState="pending_epoch"
        if(!socket.send(JSONObject().put("type","watch_sync_hello").put("nonce",exact.nonce).toString())) {
            watchHello=null;watchSyncState="not_synced";return
        }
        watchTimeout=watchTimers.schedule({synchronized(this){
            if(watchHello===exact){watchHello=null;watchSyncState="ack_timeout"
                if(attempt<2 && socket===currentSocket && enabled && state=="CONNECTED")sendWatchHello(ctx,attempt+1)
            }
        }},15,TimeUnit.SECONDS)
    }

    @Synchronized private fun watchReady(ctx:Context,socket:WebSocket,frame:JSONObject) {
        val exact=watchHello?:return
        if(socket!==currentSocket || exact.socket!==socket || !enabled || frame.optString("nonce")!=exact.nonce || frame.opt("ok") !is Boolean)return
        watchHello=null;watchTimeout?.cancel(false)
        if(!frame.optBoolean("ok")){watchSyncState=if(frame.optString("reason")=="disabled")"disabled" else "rejected";return}
        val epoch=frame.opt("epoch") as? String
        if(epoch==null||!Regex("^[A-Za-z0-9_-]{16,80}$").matches(epoch)){watchSyncState="rejected";return}
        watchEpoch=epoch;sendWatchSnapshot(ctx,0)
    }

    @Synchronized private fun sendWatchSnapshot(ctx: Context, attempt:Int) {
        val socket = currentSocket ?: return
        if (!enabled || state != "CONNECTED") return
        val epoch=watchEpoch?:return
        val nonce = java.util.UUID.randomUUID().toString()
        val frame=GitHubWatchAndroid.registry(ctx).snapshot(nonce,epoch) ?: run { watchSyncState="store_unavailable";return }
        val exact = WatchSync(socket,epoch,frame.getLong("revision"),nonce)
        watchTimeout?.cancel(false)
        watchSync = exact
        watchSyncState="pending_ack"
        if(!socket.send(frame.toString())) { watchSync=null; watchSyncState="not_synced"; return }
        watchTimeout=watchTimers.schedule({
            synchronized(this) {
                if(watchSync===exact){
                    watchSync=null;watchSyncState="ack_timeout"
                    if(attempt<2 && socket===currentSocket && enabled && state=="CONNECTED") sendWatchSnapshot(ctx,attempt+1)
                }
            }
        },15,TimeUnit.SECONDS)
    }

    @Synchronized private fun watchAck(socket: WebSocket, frame: JSONObject) {
        val pending=watchSync ?: return
        if(socket!==currentSocket || pending.socket!==socket || !enabled ||
            frame.optString("epoch")!=pending.epoch || watchEpoch!=pending.epoch ||
            frame.optLong("revision")!=pending.revision || frame.optString("nonce")!=pending.nonce || frame.opt("ok") !is Boolean) return
        watchSync=null
        watchTimeout?.cancel(false)
        watchSyncState=if(frame.optBoolean("ok"))"synced" else if(frame.optString("reason")=="disabled")"disabled" else "rejected"
    }

    @Synchronized fun start(ctx: Context) {
        if (enabled) return
        enabled = true
        generation++
        val serial = generation
        state = "CONNECTING"
        lastError = null
        val app = ctx.applicationContext
        thread(name = "appbot-bridge", isDaemon = true) {
            val key: String
            val deviceId: String
            try {
                key = DeviceBridgeKeys.key(app)
                deviceId = DeviceBridgeKeys.id(app)
            } catch (e: Exception) {
                lastError = "Credential unavailable: " + e.javaClass.simpleName
                state = "ERROR"
                enabled = false
                return@thread
            }
            var delayMs = 1_000L
            RequiredSkillsSync.load(app)
            while (enabled && serial == generation) {
                val disconnected = CountDownLatch(1)
                val request = Request.Builder().url(ENDPOINT)
                    .header("Authorization", "Device " + key)
                    .header("X-AppBot-Device-Id", deviceId).build()
                val ws = client.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (enabled && serial == generation) {
                            currentSocket = webSocket
                            RequiredSkillsSync.refreshAsync(app, client)
                            state = "CONNECTED"
                            synchronized(DeviceBridge){resetWatchSync()}
                            lastError = null
                            delayMs = 1_000L
                            if(GitHubWatchAndroid.reconcileRevocations(app,notify=false))notifyWatchesChanged(app)
                            else watchSyncState="store_unavailable"
                        } else webSocket.close(1000, "Owner disabled")
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!enabled || serial != generation || text.length > MAX_BODY * 2) return
                        if (text.length < 2048 && text.startsWith("{\"type\":\"watch_sync_ready\"")) {
                            val frame=runCatching{JSONObject(text)}.getOrNull()?:return
                            watchReady(app,webSocket,frame);return
                        }
                        if (text.length < 2048 && text.startsWith("{\"type\":\"watch_sync_ack\"")) {
                            val frame=runCatching { JSONObject(text) }.getOrNull() ?: return
                            watchAck(webSocket,frame)
                            return
                        }
                        // a receipt for a skill command the gateway answered itself: small frame, with correlated acknowledgement for a read when requested
                        if (text.length < 2048 && text.startsWith("{\"type\":\"gate_receipt\"")) {
                            val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                            val gate = ClientSessions.gate
                            // Only the non-enforcing debug fixture can talk to an older
                            // Worker during rollout. Release receipts always bind the owner.
                            val legacyDebug = BuildConfig.DEBUG && !gate.listRequired && !frame.has("owner")
                            val server = McpServer.instance
                            val sessionRefusal = if (legacyDebug) null
                                else if (server == null) "session_unknown" else server.gatewayReceiptRejection(frame)
                            val delivery = GateReceipts.applyFromBridge(gate, frame, sessionRefusal == null, sessionRefusal)
                            if (delivery.refreshCatalogue) RequiredSkillsSync.refreshAsync(app, client)
                            delivery.ack?.let { webSocket.send(it.toString()) }
                            return
                        }
                        if (concurrent.incrementAndGet() > 16) {
                            concurrent.decrementAndGet()
                            return
                        }
                        thread(name = "appbot-bridge-http", isDaemon = true) {
                            try { relay(webSocket, text) }
                            finally { concurrent.decrementAndGet() }
                        }
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (enabled && serial == generation) {
                            state = "RECONNECTING"
                            synchronized(DeviceBridge) { if(webSocket===currentSocket){resetWatchSync()} }
                            lastError = if (response != null) "WebSocket HTTP " + response.code
                                        else t.javaClass.simpleName
                        }
                        disconnected.countDown()
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        synchronized(DeviceBridge) { if(webSocket===currentSocket){resetWatchSync()} }
                        disconnected.countDown()
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                })
                currentSocket = ws
                disconnected.await()
                if (!enabled || serial != generation) break
                state = "RECONNECTING"
                Thread.sleep(delayMs)
                delayMs = (delayMs * 2).coerceAtMost(30_000L)
            }
            if (serial == generation) state = "OFF"
        }
    }

    @Synchronized fun stop() {
        enabled = false
        generation++
        state = "OFF"
        lastError = null
        currentSocket?.close(1000, "Owner disabled")
        currentSocket?.cancel()
        currentSocket = null
        resetWatchSync()
    }

    /** Known only inside this process: what tells McpServer a request really came over this bridge. Never sent off the phone. */
    internal val proof: String = java.util.UUID.randomUUID().toString()

    private fun relay(ws: WebSocket, raw: String) {
        val msg = try { JSONObject(raw) } catch (_: Exception) { return }
        if (msg.optString("type") != "http_request") return
        val id = msg.optString("id")
        if (!Regex("^[0-9a-f-]{36}$").matches(id)) return
        val method = msg.optString("method")
        val target = msg.optString("path")
        val path = target.substringBefore("?")
        val reply = JSONObject().put("type", "http_response").put("id", id)
        try {
            // GitHubNotice.PATH is the gateway's own, not one it forwards for a client: not in [routes].
            require((path in routes || path == GitHubNotice.PATH) && target.startsWith("/") && !target.contains('#'))
            require(method == "GET" || method == "POST")
            val body = msg.optString("body")
            require(body.toByteArray(Charsets.UTF_8).size <= MAX_BODY)
            val url = URL("http://127.0.0.1:" + McpServer.PORT + target)
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 5_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("X-AppBot-Bridge-Origin", ISSUER)
                conn.setRequestProperty("X-AppBot-Bridge-Proof", proof)
                val headers = msg.optJSONObject("headers") ?: JSONObject()
                for (name in listOf("authorization", "content-type", "accept",
                                    "mcp-protocol-version", "mcp-session-id")) {
                    if (headers.has(name)) conn.setRequestProperty(name, headers.optString(name))
                }
                if (method == "POST") {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = conn.responseCode
                val result = ByteArrayOutputStream()
                val input = if (status >= 400) conn.errorStream else conn.inputStream
                if (input != null) input.use { stream ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val size = stream.read(buffer)
                        if (size < 0) break
                        if (result.size() + size > MAX_BODY) throw IllegalStateException("Response too large")
                        result.write(buffer, 0, size)
                    }
                }
                val outputHeaders = JSONObject()
                for (name in listOf("content-type", "location", "www-authenticate", "cache-control"))
                    conn.getHeaderField(name)?.let { outputHeaders.put(name, it) }
                if (status == 200 && method == "POST" && path == "/mcp" && headers.has("authorization")) {
                    conn.getHeaderField("mcp-session-id")?.takeIf { McpSessionIds.isIssuedIdShape(it) }
                        ?.let { outputHeaders.put("mcp-session-id", it) }
                }
                reply.put("status", status).put("headers", outputHeaders)
                     .put("body", result.toString("UTF-8"))
            } finally { conn.disconnect() }
        } catch (e: Exception) {
            reply.put("status", 502).put("body", "Phone MCP unavailable")
                 .put("headers", JSONObject().put("content-type", "text/plain"))
            lastError = e.javaClass.simpleName
        }
        ws.send(reply.toString())
    }
}
