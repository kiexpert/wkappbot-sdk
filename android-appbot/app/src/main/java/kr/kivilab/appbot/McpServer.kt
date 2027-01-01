package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.BufferedWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import kr.kivilab.appbot.ui.DictationAutoStartup
import kr.kivilab.appbot.ui.DictationCanaryModels
import kr.kivilab.appbot.ui.DictationBacklog
import kr.kivilab.appbot.ui.DictationForegroundGate
import kr.kivilab.appbot.ui.DictationLiveReport
import kr.kivilab.appbot.ui.DictationLiveStats
import kr.kivilab.appbot.ui.DictationModelDownload
import kr.kivilab.appbot.ui.DictationStreamEngine
import kr.kivilab.appbot.ui.DictationWindowEngine
import kr.kivilab.appbot.ui.AndroidDictationClipRing
import kr.kivilab.appbot.ui.PrivateDictationArchive
import kr.kivilab.appbot.ui.DictationStatus
import kr.kivilab.appbot.ui.DictationStereoTrial
import kr.kivilab.appbot.ui.StereoCaptureContract
import kr.kivilab.appbot.ui.DictationStatusTimeline
import kr.kivilab.appbot.ui.OwnerOfflineDictation
import java.util.concurrent.Executors

/**
 * Foreground service hosting a minimal MCP endpoint (JSON-RPC 2.0 over HTTP POST /mcp).
 * Bound to 127.0.0.1 only. Every request needs "Authorization: Bearer <token>".
 * No external MCP library: the protocol surface is initialize, tools/list, tools/call.
 */
class McpServer : Service() {

    companion object {
        const val PORT = 8765

        internal fun offlineDictationEngineAvailable() =
            BuildConfig.OFFLINE_DICTATION && Build.SUPPORTED_ABIS.contains("arm64-v8a")
        const val CHANNEL_ID = "appbot_mcp"
        const val NOTIF_ID = 8765
        const val ACTION_STOP = "kr.kivilab.appbot.STOP"
        private const val ACTION_DICTATION_STOP = "kr.kivilab.appbot.DICTATION_STOP"
        private const val ACTION_FLOW_STOP = "kr.kivilab.appbot.FLOW_STOP"
        private const val EXTRA_DICTATION_NOTICE = "dictation_notice"
        const val PREFS = "appbot"
        const val KEY_TOKEN = "token"

        val GLOBAL_ACTIONS = listOf("back", "home", "recents", "notifications", "quick_settings", "power_dialog", "lock_screen")

        val TOOLS = listOf(
            "wkappbot_cli", "a11y_tree", "a11y_find", "a11y_click", "a11y_type", "a11y_scroll", "global_action", "open_portal", "ime_type", "ime_key", AccessibilityImeStatus.NAME, DictationLiveReport.TOOL,
            "browser_open", "browser_eval", "browser_screenshot", "browser_snapshot", "browser_find", "browser_act", "browser_fill_form", "browser_type", "browser_click", "browser_need_human"
        )

        @Volatile
        var instance: McpServer? = null
            private set

        /**
         * GET /health status, built whether or not this service is currently running: the setup
         * checklist and the /health HTTP route (no bearer token required) share this, so they
         * never disagree about the same gate. Never includes the bearer token.
         */
        fun buildHealthJson(ctx: Context): JSONObject {
            val svc = instance
            val a11yEnabled = DeviceChecks.isAccessibilityServiceEnabled(ctx)
            return JSONObject()
                .put("version", DeviceChecks.appVersionName(ctx))
                .put("signing", if (DeviceChecks.isDebugBuild(ctx)) "debug" else "release")
                .put("accessibilityServiceEnabled", a11yEnabled)
                .put("accessibilityServiceBound", AppBotA11yService.instance != null)
                .put(
                    "restrictedSettingsState",
                    if (a11yEnabled) "lifted (inferred: service is enabled)" else "unknown (no direct API; likely still restricted)"
                )
                .put("batteryOptimizationExempt", DeviceChecks.isIgnoringBatteryOptimizations(ctx))
                .put("notificationPermissionGranted", DeviceChecks.hasNotificationPermission(ctx))
                .put("foregroundServiceAlive", svc != null)
                .put("mcpPortListening", svc?.running == true)
                .put("uptimeSeconds", if (svc != null) (System.currentTimeMillis() - svc.startTimeMs) / 1000 else 0)
                .put("lastToolCallAtEpochMs", svc?.lastToolCallAtMs ?: JSONObject.NULL)
                .put("lastToolCallError", svc?.lastToolCallError ?: JSONObject.NULL)
                .put("tunnel", TunnelManager.statusJson(ctx))
                .put("deviceBridge", JSONObject().put("id", DeviceBridgeKeys.id(ctx))
                    .put("state", DeviceBridge.state).put("lastError", DeviceBridge.lastError ?: JSONObject.NULL))
                .put("update", UpdateManager.statusJson(ctx))
                // Per-AI identity (step 7): named tokens and their live sessions. Never the token
                // values themselves -- see ClientSessions.sessionsJson()'s own doc comment.
                .put("tokenCount", ClientSessions.list(ctx).size)
                .put("sessions", ClientSessions.sessionsJson())
                .put("eyeOverlayShowing", EyeOverlayService.isShowing)
                .put("eyeOverlayError", EyeOverlayService.lastError ?: JSONObject.NULL)
                .put("skipAd", JSONObject()
                    .put("enabled", YoutubeSkipAd.isEnabled(ctx))
                    .put("pressCount", YoutubeSkipAd.pressCount(ctx))
                    // In-app timestamps, not a UI-dump proxy -- see YoutubeSkipAd's own doc
                    // comment on why CI reads these instead of polling uiautomator for the
                    // <1s latency proof.
                    .put("fixtureShownAtEpochMs", YoutubeSkipAd.fixtureShownAtEpochMs ?: JSONObject.NULL)
                    .put("lastPressedAtEpochMs", YoutubeSkipAd.lastPressedAtEpochMs ?: JSONObject.NULL)
                    .apply {
                        if (DeviceChecks.isDebugBuild(ctx)) {
                            val proof = YoutubeSkipAd.fixtureProof
                            put("fixtureDisplayId", proof?.displayId ?: JSONObject.NULL)
                            put("fixtureClickedAtEpochMs", proof?.clickedAtEpochMs ?: JSONObject.NULL)
                            put("fixtureRoute", YoutubeSkipAd.fixtureRoute ?: JSONObject.NULL)
                        }
                    })
        }

        /**
         * Same live state as [buildHealthJson], but just the pieces that change while an AI is
         * connected -- what GET /mcp/events (step 3's SSE stream) actually pushes. A separate
         * function, not a reuse of buildHealthJson, because the event stream must never re-run
         * buildHealthJson's device-permission checks (Settings.Secure reads, PackageManager
         * calls) on every poll tick; this is the live-only subset, cheap enough to call every
         * few hundred milliseconds.
         */
        fun buildEventsJson(ctx: Context): JSONObject = JSONObject()
            .put("sessions", ClientSessions.sessionsJson())
            .put("tunnel", TunnelManager.statusJson(ctx))
            .put("eyeOverlayShowing", EyeOverlayService.isShowing)
            .put("skipAd", JSONObject()
                .put("enabled", YoutubeSkipAd.isEnabled(ctx))
                .put("pressCount", YoutubeSkipAd.pressCount(ctx)))
    }

    private var server: ServerSocket? = null
    @Volatile var running = false
        private set
    private var startTimeMs = 0L
    @Volatile private var lastToolCallAtMs: Long? = null
    @Volatile private var lastToolCallError: String? = null
    @Volatile private var lastToolName: String? = null
    private var lastNotifyMs = 0L

    override fun onCreate() {
        super.onCreate()
        ClientSessions.ensureAtLeastOne(this)
        thread(name = "appbot-shell-check", isDaemon = true) { ShellTool.shell(applicationContext) } // self-check only, no shell kept running
        AiMailboxFile.open(this) // before the notice below: messages queued before the restart come back first
        AiLifecycleHost.started(this) // one "back online" notice to the pairings the last graceful stop saved
        startTimeMs = System.currentTimeMillis()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DICTATION_STOP) {
            // Only the current microphone notification can stop a matching live capture.
            // A stale PendingIntent must neither launch MCP nor stop a newer consent session.
            val notice = dictationStopNoticeId
            if (notice != null && notice == intent.getStringExtra(EXTRA_DICTATION_NOTICE)) {
                DictationAutoStartup.stop(this)
            } else if (!running && notice == null) stopSelf(startId)
            return if (running || notice != null) START_STICKY else START_NOT_STICKY
        }
        if (intent?.action == ACTION_FLOW_STOP) {
            FlowRunner.current?.cancel()
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            // MCP kill switch remains under Home > Advanced. The microphone notice only stops dictation.
            // Prevent a later package replacement or sticky restart from reconnecting.
            DeviceBridge.setOwnerEnabled(this, false)
            if (BuildConfig.OFFLINE_DICTATION) DictationAutoStartup.setEnabled(this, false)
            AiLifecycleHost.stopping(this, "exit")
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        if (!running) startServer()
        RuntimeHost.serviceStarted(this)
        if (DeviceBridge.ownerEnabled(this)) DeviceBridge.start(this)
        return START_STICKY
    }

    override fun onDestroy() {
        dictationWorker?.requestStop()
        running = false
        instance = null
        AiLifecycleHost.stopping(this, "stopped") // no-op when exit/update already notified in this process
        AiNotificationTools.mailbox.disconnectReceivers()
        RuntimeHost.serviceStopped()
        BrowserLens.shutdown() // no lens card outlives the server
        DeviceBridge.stop() // remote reverse WebSocket is also stopped by MCP kill switch
        TunnelManager.stop() // the kill switch (Stop MCP server) also tears down the tunnel
        try { server?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (RuntimePolicy.isMemoryPressure(level)) RuntimeHost.memoryPressure(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        RuntimeHost.memoryPressure(null)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "WKAppBot MCP", NotificationManager.IMPORTANCE_LOW))
        }
        if (BuildConfig.OFFLINE_DICTATION && dictationToken != null) {
            // An unrelated MCP start must not silently remove or regrant the microphone type.
            return
        }
        startForeground(NOTIF_ID, buildStatusNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private val dictationGate = DictationForegroundGate { DictationStatusTimeline.events.phase(it.name) }
    @Volatile private var dictationToken: DictationForegroundGate.Token? = null
    @Volatile private var dictationWorker: OwnerOfflineDictation? = null
    @Volatile private var dictationNoticeVisible = false
    @Volatile private var dictationStopNoticeId: String? = null
    internal val dictationCanaryPhase get() = dictationGate.phase
    @Volatile private var dictationDisplayEpoch = 0L

    // Local UI revision only, neither a capture token nor a transport identifier.
    // Recheck existing authorization around this read; no additional authority.
    internal fun dictationActiveDisplayEpoch(): Long? {
        val token = dictationToken ?: return null
        val worker = dictationWorker ?: return null
        return dictationGate.captureRead(token, { dictationNoticeVisible },
            { checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            { instance === this && dictationToken === token && dictationWorker === worker &&
                dictationGate.phase == DictationForegroundGate.Phase.ACTIVE },
            { dictationDisplayEpoch })
    }

    /** Visible owner UI reads only the current audio-backed tentative preview and capture phase. */
    internal fun dictationLiveSnapshot(): kr.kivilab.appbot.ui.DictationLiveRows.Snapshot? {
        val token = dictationToken ?: return null
        val worker = dictationWorker ?: return null
        return dictationGate.captureRead(token, { dictationNoticeVisible },
            { checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            { instance === this && dictationToken === token && dictationWorker === worker },
            { worker.liveSnapshot()?.copy(captureActive = dictationGate.phase == DictationForegroundGate.Phase.ACTIVE) })
    }

    internal fun dictationStereoMode(): DictationStereoTrial.Mode? {
        val token = dictationToken ?: return null
        val worker = dictationWorker ?: return null
        return dictationGate.captureRead(token, { dictationNoticeVisible },
            { checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            { instance === this && dictationToken === token && dictationWorker === worker },
            { worker.currentStereoMode() })
    }

    private fun dictationStereoStartupDiagnostic(): StereoCaptureContract.StartupDiagnostic? {
        val token = dictationToken ?: return null
        val worker = dictationWorker ?: return null
        return dictationGate.captureRead(token, { dictationNoticeVisible },
            { checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            { instance === this && dictationToken === token && dictationWorker === worker },
            { worker.currentStereoStartupDiagnostic() })
    }

    private fun dictationQueueSnapshot(): kr.kivilab.appbot.ui.DictationQueueSnapshot? {
        val token = dictationToken ?: return null
        val worker = dictationWorker ?: return null
        return dictationGate.captureRead(token, { dictationNoticeVisible },
            { checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            { instance === this && dictationToken === token && dictationWorker === worker },
            { worker.captureQueueSnapshot() })
    }

    /** `dictation status` and the dictation_status tool: one JSON, built on the calling thread from published snapshots only. */
    private fun dictationStatus(scope: DictationStatus.Route, sentences: Int): JSONObject {
        val all = scope == DictationStatus.Route.ALL
        val queue = if (all) dictationQueueSnapshot() else null
        return DictationStatus.read(applicationContext, scope, offlineDictationEngineAvailable(), dictationCanaryPhase, queue,
            stereoMode = { dictationStereoMode() }, stereoDiagnostic = { dictationStereoStartupDiagnostic() },
            detail = { dictationDetail(sentences, queue?.historicalLoss == true) })
    }

    /** Recognized words follow the owner's one content-reading switch, "MCP 창 캡처 허용" ([WindowCapture]); off by default. */
    private fun dictationDetail(sentences: Int, queueLost: Boolean): JSONObject {
        val ctx = applicationContext
        val window = DictationWindowEngine.current() != null
        val models = (if (window) DictationCanaryModels.window else DictationCanaryModels.stream).map { it.first }
        val root = ctx.noBackupFilesDir.resolve("offline-models")
        val present = models.sumOf { m -> root.resolve(m.sha256 + ".model").takeIf { it.isFile && it.length() == m.size }?.length() ?: 0L }
        val total = models.sumOf { it.size }
        val saved = runCatching {
            if (sentences == 0) emptyList() else PrivateDictationArchive.openExisting(ctx)?.use { it.recent(sentences) }.orEmpty()
                .map { DictationLiveReport.Sentence(it.spokenAt(), it.displayedText()) }
        }.getOrNull()
        // Counts, bytes and newest file name of the app-private clip ring only; never audio or clip text.
        val clips = runCatching { AndroidDictationClipRing.readSummary(ctx) }.getOrNull()
        val inputs = DictationLiveReport.Inputs(
            DictationLiveReport.Model(DictationModelDownload.streamingBytes, present, total, present == total,
                if (window) DictationWindowEngine.MODEL_ID else DictationLiveReport.MODEL_ID),
            window || DictationStreamEngine.current() != null, dictationCanaryPhase == DictationForegroundGate.Phase.ACTIVE, dictationStereoMode(),
            DictationBacklog.level, queueLost, DictationLiveStats.current.snapshot(), saved, BuildConfig.VERSION_CODE.toLong(),
            System.currentTimeMillis(), clips)
        return DictationLiveReport.json(inputs) { if (WindowCapture.enabled(ctx)) WindowCapture.generation(ctx) else null }
    }

    /** Called only from the visible, opted-in owner UI, never an intent or MCP tool. */
    internal fun startDictationCanary(activity: ComponentActivity): Boolean {
        if (!offlineDictationEngineAvailable() || !running || instance !== this ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !activity.hasWindowFocus() || !DeviceChecks.hasNotificationPermission(this)) return false
        if (!canShowExistingMcpNotice()) return false
        val permitted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val token = dictationGate.start(visible = true, permission = permitted) { setDictationMicType(true) }
            ?: return false
        dictationDisplayEpoch++
        dictationToken = token
        dictationNoticeVisible = true
        val executor = Executors.newSingleThreadExecutor { Thread(it, "appbot-offline-dictation") }
        val owner = OwnerOfflineDictation.start(
            context = this, ownerRequested = true, visibleAtRequest = true,
            microphoneFgsCurrent = { instance === this && dictationNoticeVisible && dictationGate.authorized(token) },
            model = DictationCanaryModels.asr, vadModel = DictationCanaryModels.vad, worker = executor,
            onListening = { notifyHandler.post { dictationGate.ready(token) } },
            afterClose = {
                executor.shutdown()
                notifyHandler.post {
                    if (instance === this) finishDictationCanary(token)
                }
            },
        )
        if (owner == null) {
            executor.shutdown()
            finishDictationCanary(token)
            return false
        }
        dictationWorker = owner
        notifyHandler.postDelayed(object : Runnable {
            override fun run() {
                if (instance !== this@McpServer || !dictationGate.authorized(token)) return
                dictationNoticeVisible = canShowExistingMcpNotice()
                if (!dictationNoticeVisible) stopDictationCanary() else notifyHandler.postDelayed(this, 500)
            }
        }, 500)
        return true
    }

    private fun canShowExistingMcpNotice(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        return nm.areNotificationsEnabled() &&
            (nm.getNotificationChannel(CHANNEL_ID)?.importance ?: NotificationManager.IMPORTANCE_NONE) >
            NotificationManager.IMPORTANCE_NONE
    }

    internal fun stopDictationCanary() {
        if (!BuildConfig.OFFLINE_DICTATION) return
        val token = dictationToken ?: return
        dictationGate.stop(token) { dictationWorker?.requestStop() }
    }

    private fun finishDictationCanary(token: DictationForegroundGate.Token) {
        if (dictationToken !== token) return
        dictationWorker = null
        dictationNoticeVisible = false
        dictationGate.finishAfterWorkerRelease(
            token, serviceCurrent = { instance === this && dictationToken === token },
            defer = { retry -> notifyHandler.postDelayed({ retry() }, 250) },
            restoreMcpOnly = { setDictationMicType(false) },
            onRestored = { dictationToken = null },
            onGiveUp = {
                // Could not retype to special-use only: drop the foreground state so no mic FGS type lingers.
                try { stopForeground(Service.STOP_FOREGROUND_DETACH) } catch (_: RuntimeException) {}
                dictationToken = null
                dictationStopNoticeId = null
                refreshNotification()
            },
        )
    }

    private fun setDictationMicType(enable: Boolean): Boolean {
        return try {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (enable) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            // Existing, unobscured notice only; preserve the platform microphone indicator.
            // A fresh identifier never lets a delayed click stop a future capture.
            val notice = if (enable) java.util.UUID.randomUUID().toString() else null
            startForeground(NOTIF_ID, buildStatusNotification(notice), type)
            dictationStopNoticeId = notice
            true
        } catch (_: RuntimeException) { false }
    }

    /** Re-post the one persistent notification with fresh status (at most every 2 s); same id and channel, so never a second notification. */
    private val notifyHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var notifyPending = false

    private fun refreshNotification() {
        if (instance !== this) return
        val now = System.currentTimeMillis()
        if (now - lastNotifyMs < 2000) {
            // Throttled: post once more when the window ends, so a call made right after initialize never leaves a stale line.
            if (!notifyPending) {
                notifyPending = true
                notifyHandler.postDelayed({ notifyPending = false; refreshNotification() }, 2000 - (now - lastNotifyMs) + 50)
            }
            return
        }
        lastNotifyMs = now
        // Keep notification construction on the calling thread as before, but serialize
        // the actual post with foreground retyping. Discard stale microphone controls.
        val notice = dictationStopNoticeId
        val notification = try { buildStatusNotification(notice) } catch (_: Exception) { return }
        notifyHandler.post {
            if (instance === this && dictationStopNoticeId == notice) {
                try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification) } catch (_: Exception) {}
            }
        }
    }

    /**
     * The persistent notification shows connected/waiting, which AIs, tool count,
     * last tool call, core version, a pending update, and one short line for missing permissions. Tapping opens the app
     * (Home checklist). The microphone FGS additionally offers a dictation-only Stop action.
     * MCP's own kill switch remains under Advanced.
     */
    private fun buildStatusNotification(dictationNotice: String? = dictationStopNoticeId): Notification {
        val ais = ClientSessions.liveSessions().map { it.clientInfo?.optString("name").orEmpty().ifEmpty { it.tokenName } }.distinct()
        val toolCount = runCatching { toolList().length() }.getOrDefault(0)
        val last = lastToolCallAtMs?.let {
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(it))
            "last call $t ${lastToolName.orEmpty()}"
        } ?: "no tool calls yet"
        val core = CoreHost.status(applicationContext).optString("coreVersion", "").takeIf { it.isNotEmpty() && it != "null" }
        val upd = UpdateManager.statusJson(this)
        val updLine = upd.optString("latestVersionName", "").takeIf {
            it.isNotEmpty() && it != "null" && upd.optLong("latestVersionCode", -1) > upd.optLong("installedVersionCode", -1)
        }?.let { "update $it available" }
        val missing = listOf(
            DeviceChecks.isAccessibilityServiceEnabled(this),
            DeviceChecks.isIgnoringBatteryOptimizations(this),
            DeviceChecks.hasNotificationPermission(this),
            DeviceChecks.canInstallUnknownApps(this),
            android.provider.Settings.canDrawOverlays(this),
        ).count { !it }
        val lines = ArrayList<String>()
        lines.add(if (ais.isEmpty()) "AIs: none connected" else "AIs ${ais.size}: ${ais.joinToString(", ")}")
        lines.add("tools $toolCount · $last" + (core?.let { " · core $it" } ?: ""))
        updLine?.let { lines.add(it) }
        if (missing > 0) lines.add("권한 ${missing}개 필요")
        val openPi = android.app.PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        if (dictationNotice != null) lines.add(0, "속삭속기 중")
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentIntent(openPi)
            .setContentTitle(if (ais.isEmpty()) "AppBot waiting" else "AppBot connected")
            .setContentText(lines.first())
            .setStyle(Notification.BigTextStyle().bigText(lines.joinToString("\n")))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (dictationNotice != null) {
            val stopPi = android.app.PendingIntent.getService(
                this, 0, Intent(this, McpServer::class.java)
                    .setAction(ACTION_DICTATION_STOP)
                    .setData(android.net.Uri.parse("appbot://dictation-stop/$dictationNotice"))
                    .putExtra(EXTRA_DICTATION_NOTICE, dictationNotice),
                android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                "속삭속기 중지", stopPi,
            ).build())
        }
        FlowRunner.current?.let {
            val stopPi = android.app.PendingIntent.getService(this, 1,
                Intent(this, McpServer::class.java).setAction(ACTION_FLOW_STOP), android.app.PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                "흐름 중지", stopPi).build())
        }
        return builder.build()
    }

    private fun startServer() {
        running = true
        thread(name = "mcp-accept") {
            try {
                // Loopback only: the bind address itself refuses any non-loopback peer.
                val s = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                server = s
                while (running) {
                    val client = s.accept()
                    thread(name = "mcp-client") { handle(client) }
                }
            } catch (_: Exception) {
                running = false
            }
        }
    }

    private fun handle(sock: Socket) {
        sock.use { c ->
            // Defence in depth: refuse any peer that is not loopback.
            if (!c.inetAddress.isLoopbackAddress) return
            c.soTimeout = 10_000
            val input = c.getInputStream().buffered()
            fun readLine(): String? {
                val bytes = java.io.ByteArrayOutputStream()
                while (bytes.size() < 8192) {
                    val b = input.read()
                    if (b == -1) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
                    if (b == 10) return bytes.toString("UTF-8").trimEnd('\r')
                    bytes.write(b)
                }
                throw java.io.IOException("HTTP line too long")
            }
            val writer = BufferedWriter(OutputStreamWriter(c.getOutputStream(), Charsets.UTF_8))
            val requestLine = readLine() ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length !in 0..1_048_576) return
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) break
                read += n
            }
            if (requestLine.substringBeforeLast(" ").substringBefore("?") == "GET /health") {
                // No bearer token required (the owner's measurement screen reads this before
                // enabling anything), and it carries no screen data and never the token itself.
                respond(writer, 200, buildHealthJson(this).toString(), "application/json")
                return
            }
            val requestParts = requestLine.split(" ")
            val method = requestParts.getOrElse(0) { "" }
            val target = requestParts.getOrElse(1) { "" }
            val path = target.substringBefore("?")
            val query = target.substringAfter("?", "")
            val host = headers["host"].orEmpty().substringBefore(":").lowercase()
            val tunnelBase = TunnelManager.url?.trimEnd('/')
            val publicBase = when {
                headers["x-appbot-bridge-origin"] == "https://wkappbot-mcp.kiexpert.workers.dev" ->
                    "https://wkappbot-mcp.kiexpert.workers.dev"
                tunnelBase != null -> tunnelBase
                host == "localhost" || host == "127.0.0.1" -> "http://127.0.0.1:$PORT"
                TunnelManager.state == TunnelManager.State.RUNNING &&
                    Regex("^[a-z0-9][a-z0-9.-]{1,250}$").matches(host) -> "https://$host"
                else -> null
            }
            val requestBody = String(body, 0, read, Charsets.UTF_8)
            if (publicBase != null) {
                val oauth = ChatGptOAuth.route(this, method, path, query, requestBody, publicBase)
                if (oauth != null) {
                    respond(writer, oauth.status, oauth.body, oauth.type, oauth.headers)
                    return
                }
            }
            val challenge = if (publicBase != null) mapOf(
                "WWW-Authenticate" to "Bearer resource_metadata=\"$publicBase/.well-known/oauth-protected-resource\", scope=\"appbot:control\""
            ) else emptyMap()
            val auth = headers["authorization"]
            val presented = if (auth != null && auth.startsWith("Bearer ")) auth.removePrefix("Bearer ") else null
            val oauthAuthorized = presented != null && publicBase != null &&
                ChatGptOAuth.isAccessValid(this, presented, publicBase)
            val authorized = presented != null && (ClientSessions.isValid(this, presented) || oauthAuthorized)
            if (requestLine.startsWith("GET /mcp/events ")) {
                if (!authorized) {
                    respond(writer, 401, "", headers = challenge)
                    return
                }
                val eventToken = presented!!
                val eventOwner = SessionLog.ownerKey(eventToken)
                val eventSession = headers["mcp-session-id"]
                if (eventSession != null) {
                    val valid = runCatching { sessionIds.check(eventOwner, eventSession) }.getOrNull()
                    if (valid == null) { respond(writer, 503, McpSessionIds.UNAVAILABLE_BODY, "application/json"); return }
                    if (!valid) { respond(writer, 404, McpSessionIds.NOT_FOUND_BODY, "application/json"); return }
                }
                handleSse(c, writer, eventToken, publicBase, eventSession)
                return
            }
            if (method == "GET" && path == "/mcp") {
                // Streamable HTTP permits HTTP 405 when GET SSE is not implemented.
                respond(writer, 405, "", headers = mapOf("Allow" to "POST"))
                return
            }
            // A notice about GitHub from the gateway: only over the device bridge, whose proof never leaves this process.
            if (method == "POST" && path == GitHubNotice.PATH) {
                val fromBridge = headers["x-appbot-bridge-proof"] == DeviceBridge.proof
                val status=if(fromBridge && runCatching{JSONObject(requestBody).optBoolean("registry",false)}.getOrDefault(false)) {
                    if(!GitHubWatchAndroid.reconcileRevocations(applicationContext)){respond(writer,503,"");return}
                    AiNotificationTools.syncRegistered(applicationContext)
                    val ids=AiNotificationTools.registeredPairings(applicationContext).map{it.id}.toSet()
                    GitHubNotice.deliver(requestBody,AiNotificationTools.mailbox,GitHubWatchAndroid.registry(applicationContext),ids,{ AiMailboxFile.flushNow() }) { id,repo ->
                        OwnerGitWorkspace.watchStillEnrolled(applicationContext,id,repo)
                    }
                } else if(fromBridge) GitHubNotice.deliver(requestBody,AiNotificationTools.mailbox) else 404
                respond(writer,status,"")
                return
            }
            if (!requestLine.startsWith("POST /mcp ")) {
                respond(writer, 404, "")
                return
            }
            if (!authorized) {
                respond(writer, 401, "", headers = challenge)
                return
            }
            // MCP session ids are server-minted at an authenticated initialize and checked against THIS caller before anything else runs (McpSessionIds).
            val owner = SessionLog.ownerKey(presented!!)
            val isInitialize = runCatching { JSONObject(requestBody).optString("method") == "initialize" }.getOrDefault(false)
            val presentedSession = headers["mcp-session-id"]
            // A reverse bridge also arrives over loopback; that is not a direct local session.
            val directLocal = !oauthAuthorized && tunnelBase == null &&
                TunnelManager.state != TunnelManager.State.STARTING && TunnelManager.state != TunnelManager.State.RUNNING &&
                !headers.containsKey("x-appbot-bridge-origin") && (host == "localhost" || host == "127.0.0.1")
            var sessionForCall: String? = null
            var mintedSession: String? = null
            if (isInitialize) {
                mintedSession = sessionIds.open(owner, directLocal) // a client-supplied id on initialize is ignored
                sessionForCall = mintedSession
            } else if (presentedSession != null) {
                val ok = try { sessionIds.check(owner, presentedSession) } catch (_: Throwable) {
                    respond(writer, 503, McpSessionIds.UNAVAILABLE_BODY, "application/json"); return
                }
                if (!ok) { respond(writer, 404, McpSessionIds.NOT_FOUND_BODY, "application/json"); return }
                sessionForCall = presentedSession
            }
            // Which app is calling: the owner of this loopback connection, when the OS lets us read it (else clientInfo alone names it).
            val callerUid = runCatching { CallerResolver.resolveUid(c.port, PORT) }.getOrNull()
            val callerPackage = callerUid?.let { CallerResolver.packageFor(this, it) }
            val owns = ownerDecision(headers["x-appbot-bridge-proof"], presented!!, oauthAuthorized, publicBase)
            val reply = dispatch(requestBody, presented,
                ownerGitOAuth = owns.allowed, publicBase = publicBase, callerUid = callerUid, callerPackage = callerPackage,
                sessionHeader = sessionForCall, localTransport = directLocal, ownerAsk = owns.ask)
            val sessionHeaders = mintedSession?.let { mapOf("Mcp-Session-Id" to it) } ?: emptyMap()
            if (reply == null) respond(writer, 202, "", headers = sessionHeaders) else respond(writer, 200, reply.toString(), "application/json", sessionHeaders)
        }
    }

    /**
     * One SSE stream per AI session (step 3 of the Cloudflare free-tier relay spec): keeps the
     * socket open and pushes [McpServer.buildEventsJson] whenever it changes, but never more than
     * once per second -- several state changes in the same second coalesce into the next push,
     * never a burst. A `: keepalive` comment line goes out every 45s of otherwise-idle connection
     * (inside the free-tier spec's 30-60s band) so the tunnel's own idle timeout never fires and a
     * client watching the stream can tell it's still alive without ever polling. No bearer token
     * is ever written into this stream; the caller (handle()) already validated it before this
     * call, same as every other authenticated route.
     */
    private fun handleSse(c: Socket, writer: BufferedWriter, token: String, publicBase: String?, session: String?) {
        writer.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n\r\n")
        writer.flush()
        ClientSessions.recordActivity(this, token)
        var lastPayload: String? = null
        var lastSentAtMs = 0L
        val minPushIntervalMs = 1_000L
        val keepaliveIntervalMs = 45_000L
        try {
            while (running && !c.isClosed) {
                if (!ClientSessions.isValid(this, token) &&
                    (publicBase == null || !ChatGptOAuth.isAccessValid(this, token, publicBase))) break
                val event = buildEventsJson(this)
                // Only the named bearer on this stream gets its mailbox count. Do not add text to SSE or /health.
                AiNotificationTools.withCaller(this, token, publicBase) { pairing ->
                    val key = session?.takeIf { sessionIds.check(SessionLog.ownerKey(token), it) }?.let(LocalAiTools::journalId)
                    event.put("aiNotificationsPending", AiNotificationTools.mailbox.pending(pairing.id, key))
                }
                val payload = event.toString()
                val now = System.currentTimeMillis()
                if (payload != lastPayload && now - lastSentAtMs >= minPushIntervalMs) {
                    writer.write("data: $payload\n\n")
                    writer.flush()
                    lastPayload = payload
                    lastSentAtMs = now
                } else if (now - lastSentAtMs >= keepaliveIntervalMs) {
                    writer.write(": keepalive\n\n")
                    writer.flush()
                    lastSentAtMs = now
                }
                Thread.sleep(500)
            }
        } catch (_: Exception) {
            // Client disconnected (or the server is shutting down) -- same as any other socket
            // read/write failure elsewhere in this class, this just ends the stream quietly.
        }
    }

    /** The one owner-write answer for a request; every owner gate below reads what this says. */
    private fun ownerDecision(proof: String?, token: String, oauthAuthorized: Boolean, publicBase: String?): OwnerWriteConsent.Decision {
        val viaBridge = proof != null && java.security.MessageDigest.isEqual(proof.toByteArray(), DeviceBridge.proof.toByteArray())
        val named = if (oauthAuthorized) null
            else ClientSessions.nameFor(this, token)?.let { OwnerAsk(ClientRegistry.digest(token), it) }
        return OwnerWrite.consent(this).decision(BuildConfig.OWNER_GIT_RELEASE, oauthAuthorized, publicBase, viaBridge, named)
    }

    /** An owner gate's refusal: the plain sentence, or, for a connection that may ask, the card on the phone. */
    private fun ownerRefusal(message: String, ask: OwnerAsk?): JSONObject {
        if (ask == null) return textResult(message, true)
        val waiting = OwnerWrite.consent(this).ask(ask.tokenId, ask.name)
        if (waiting.raise) OwnerWriteNotice.show(applicationContext, waiting.card)
        val answer = waiting.answer()
        return textResult(answer.toString(), true).put("structuredContent", answer)
    }

    /** A write whose saved GitHub sign-in cannot work is answered here, before [ownerRefusal] can raise a card. */
    private fun signInRefusal(target: String?, nativeGit: Boolean, ownerGitOAuth: Boolean, ask: OwnerAsk?): JSONObject? {
        val answer = OwnerSignInGate.answer(BuildConfig.OWNER_GIT_RELEASE, ownerGitOAuth,
            ask != null && !OwnerWrite.consent(this).denied(ask.tokenId),
            { OwnerGitWorkspace.signInProblem(applicationContext, target, nativeGit) },
            { OwnerGitWorkspace.enrolledRepository(applicationContext) }) ?: return null
        return textResult(answer.toString(), true).put("structuredContent", answer)
    }

    private val sessionIds by lazy {
        McpSessionIds(store = object : McpSessionIds.Store {
            private val prefs = applicationContext.getSharedPreferences("mcp_sessions", MODE_PRIVATE)
            override fun load() = prefs.getString("ids", null)
            override fun save(text: String) = prefs.edit().putString("ids", text).apply()
        })
    }

    internal fun gatewayReceiptRejection(frame: JSONObject): String? =
        GateReceipts.sessionRejection(sessionIds, frame)
    private val localAi = LocalAiTools({ owner, id -> sessionIds.isLocal(owner, id) }, { DeviceBridgeKeys.id(applicationContext).takeLast(8) }).also { t -> AppChat.tools = t; t.onIncoming = { id, name, text -> if (!MainActivity.topResumed) AiReplyNotification.post(applicationContext, id, name, text) } }

    private fun respond(w: BufferedWriter, code: Int, body: String, type: String = "text/plain", headers: Map<String, String> = emptyMap()) {
        val reason = when (code) { 200 -> "OK"; 201 -> "Created"; 202 -> "Accepted"; 302 -> "Found"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 429 -> "Too Many Requests"; 503 -> "Service Unavailable"; else -> "Not Found" }
        val bytes = body.toByteArray(Charsets.UTF_8)
        w.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n")
        for ((name, value) in headers) w.write("$name: $value\r\n")
        w.write("\r\n")
        w.write(body)
        w.flush()
    }

    /** The session recorder + harness judge; the same class the JVM host runs (only the judge, the log and the unlogged-tool test are the phone's own). */
    private val recorder by lazy {
        McpSessionRecorder(ClientSessions.registry, { SessionLogs.get(applicationContext) },
            { tool, args, caller, recent -> HarnessCore.decide(applicationContext, tool, args, caller, recent) },
            { name -> name in SessionTools.NAMES || LocalAiTools.owns(name) })
    }

    /** What the shared [McpDispatcher] needs from the phone: the Android verbs, the foreground-service status hooks and the Play action guard. */
    private val backend = object : McpBackend {
        override val debuggable: Boolean get() = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        override fun gateBypassed() = gateBypassedForEmulatorQa()
        override fun serverVersion() = DeviceChecks.appVersionName(applicationContext)
        override fun toolList() = this@McpServer.toolList()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
            WindowCapture.activity.during { this@McpServer.callTool(name, args, ownerGitOAuth, callerKey, controlReturn) }
        override fun liveSecret() = ChatGptOAuth.liveCode()
        override fun callToolAsking(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?, ownerAsk: OwnerAsk?, screenMetaAllowed: Boolean) =
            WindowCapture.activity.during { this@McpServer.callTool(name, args, ownerGitOAuth, callerKey, controlReturn, ownerAsk, screenMetaAllowed) }
        override fun ownWindowRead(name: String, args: JSONObject) = WindowCapture.activity.during {
            OwnerSignInPage.refusal(android.os.SystemClock.elapsedRealtime())?.let { textResult(it, true) }
                ?: OwnWindowRead.call(name, args)
        }
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {
            ChatGptOAuth.observePairing(this@McpServer, token, publicBase, toolCall, AiNotificationTools::observe)
        }
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = CodeRouting.wait(applicationContext, owner, service, timeoutMs)
        override fun coreBudget(request: String) = CoreHost.budget(applicationContext, request)
        override fun filesDir() = this@McpServer.filesDir
        override fun runsLocally(model: String) = AgyCommand.isLocal(model) || ChatGptDispatch.isLocal(model) || ClaudeCommand.isLocal(model)
        override fun localReady(model: String) = when {
            ChatGptDispatch.isLocal(model) -> chatGpt.ready()
            ClaudeCommand.isLocal(model) -> claude.ready()
            else -> true
        }
        private val chatGpt by lazy { ChatGptLocal(this@McpServer.filesDir) }
        private val agy by lazy {
            AgyLocal(this@McpServer.filesDir, ::assetText, ::installedVersion, { JudgeBroker.environment(applicationContext) },
                { ShellTool.childEnvironment(applicationContext) })
        }
        private val claude by lazy { ClaudeLocal(this@McpServer.filesDir) { ShellTool.childEnvironment(applicationContext) } }
        override fun localSector(model: String, brief: String, newLogin: Boolean, cli: SectorCli, deliver: (String) -> Unit) = when {
            ChatGptDispatch.isLocal(model) -> chatGpt.start(brief, newLogin, cli, deliver)
            ClaudeCommand.isLocal(model) -> claude.start(model, brief, deliver)
            else -> agy.start(model, brief, deliver)
        }
        /** Explicit opt-in install (`Agent.cmd --model claude --install`): the claude road reads the npm metadata and refuses or installs. */
        override fun agentInstall(model: String, version: String?): JSONObject = if (ClaudeCommand.isLocal(model)) claude.install(version)
            else JSONObject().put("ok", false).put("error", "no_local_install")
                .put("message", "--install installs only a local model CLI on this phone; --model $model has no local installer (agy installs itself on first use)")
        /** The agy section beside the codex answer (and the whole answer for `--model agy`); an unexpected failure stays honest. */
        private fun agyUsage(model: String = AgyUsage.MODEL): JSONObject = try {
            agy.usage(model)
        } catch (e: Exception) {
            AgyUsage.unverified(model, "usage_read_failed",
                "the agy usage could not be read (${e.javaClass.simpleName}); no percentage was read")
        }
        override fun agentUsage(model: String): JSONObject = when {
            ChatGptDispatch.isLocal(model) -> {
                // The agy read runs beside the codex read (it never delays the codex answer by more than the ceiling anyway).
                val section = java.util.concurrent.atomic.AtomicReference<JSONObject?>()
                val worker = Thread({ section.set(agyUsage()) }, "agy-usage").apply { isDaemon = true; start() }
                val codex = chatGpt.usage()
                try {
                    worker.join(AgyUsage.USAGE_MS + 1_000L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                AgyUsage.attach(codex, section.get() ?: AgyUsage.unverified(AgyUsage.MODEL, "usage_read_timeout",
                    "the agy usage did not finish in time; no percentage was read"))
            }
            AgyCommand.isLocal(model) -> agyUsage(model)
            ClaudeCommand.isLocal(model) -> AgentUsage.unverified(model, "no_local_usage_source",
                "the claude CLI has no local usage read on this phone; no percentage was read")
            else -> AgentUsage.unverified(model, "no_local_usage_source",
                "this phone reads usage only for its codex ChatGPT plan and agy CLI; --model $model has no usage source here")
        }
        override fun skillCommand(argv: List<String>) = SkillCatalogue.answer(argv)
        private fun assetText(name: String): String? = try {
            applicationContext.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: java.io.IOException) {
            null
        }
        /** Names this installed build; it changes on an install or update (null = unknown, so no first-task proof is kept). */
        private fun installedVersion(): String? = try {
            "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}/${packageManager.getPackageInfo(packageName, 0).lastUpdateTime}"
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            null
        }
        override fun noticeApps(): Set<String> = NoticeApps.picked(applicationContext)
        override fun noteCall(name: String) { lastToolCallAtMs = System.currentTimeMillis(); lastToolName = name }
        override fun noteError(text: String?) { lastToolCallError = text }
        override fun refresh() = refreshNotification()
        override fun playIsAction(tool: String) = Distribution.PLAY && Distribution.isAction(tool)
        override fun playBegin() = Distribution.beginAction()
        override fun playEnd() = Distribution.endAction()

        // The flow readers below run outside a tool call, so they refuse on their own while the sign-in page is open.
        private fun <T> flowRead(read: () -> T): T? = OwnerSignInPage.unlessOpen(android.os.SystemClock.elapsedRealtime(), read)

        override fun flowDescribe(tool: String, args: JSONObject, argv: List<String>): JSONObject? =
            flowRead { describeAim(tool, args, argv) }

        private fun describeAim(tool: String, args: JSONObject, argv: List<String>): JSONObject? {
            if (FlowSteps.browserTyping(tool, argv)) {
                val selector = if (argv.isEmpty()) args.optString("selector") else argv.getOrNull(2).orEmpty()
                return JSONObject().put("password", BrowserController.secretField(applicationContext, selector))
            }
            val svc = AppBotA11yService.instance ?: return null
            return runCatching {
                if (argv.isEmpty()) A11yLlmTools.describe(svc, tool, args)
                else PhoneSteps.call(argv)?.let { (name, a) -> A11yLlmTools.describe(svc, name, a) }
            }.getOrNull()
        }

        override fun flowLabel(words: List<String>): String? = flowRead { labelAt(words) }

        private fun labelAt(words: List<String>): String? = runCatching {
            if (words.take(2) == listOf("browser", "click")) BrowserController.labelOf(applicationContext, words[2])
            else {
                val svc = AppBotA11yService.instance
                val call = PhoneSteps.call(words)
                if (svc == null || call == null) null
                else A11yLlmTools.describe(svc, call.first, call.second)?.takeIf { it.has("label") }?.getString("label")
            }
        }.getOrNull()

        // the key stays in the Android keystore: a file rewritten by a shell command does not carry a matching digest
        override fun flowSeal(data: String): String? = runCatching {
            val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey("appbot-flow-seal", null) ?: javax.crypto.KeyGenerator
                .getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
                    init(android.security.keystore.KeyGenParameterSpec.Builder("appbot-flow-seal",
                        android.security.keystore.KeyProperties.PURPOSE_SIGN).build())
                }.generateKey()
            val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(key) }
            android.util.Base64.encodeToString(mac.doFinal(data.toByteArray()), android.util.Base64.NO_WRAP)
        }.getOrNull()

        override fun flowFront(): String? = flowRead { AppBotA11yService.instance?.rootInActiveWindow?.packageName?.toString() }

        override fun flowLocked(): Boolean =
            getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked ||
                !getSystemService(android.os.PowerManager::class.java).isInteractive

        override fun flowAwait(words: List<String>, timeoutMs: Long): String? {
            if (words.firstOrNull() != "a11y") return null
            val (pkg, target) = FlowSteps.target(words.getOrNull(2).orEmpty()) ?: return "not a phone target"
            val svc = AppBotA11yService.instance ?: return "the accessibility service is off"
            // --launch brings the app up as part of the step itself
            if ("--launch" in words) return null
            val end = android.os.SystemClock.uptimeMillis() + timeoutMs
            while (true) {
                OwnerSignInPage.refusal(android.os.SystemClock.elapsedRealtime())?.let { return it }
                val there = A11yLlmTools.missing(svc, pkg, target, words[1] == "type") ?: return null
                if (android.os.SystemClock.uptimeMillis() >= end) return there
                Thread.sleep(250)
            }
        }
    }

    private val dispatcher by lazy {
        ClientSessions.bind(applicationContext)
        McpDispatcher(ClientSessions.registry, sessionIds, AiNotificationTools.bind(applicationContext), localAi, recorder, backend)
    }

    /** JSON-RPC dispatch. Returns null for notifications (no id). `token` identifies the caller for the registry -- never logged or echoed back. */
    internal fun dispatch(raw: String, token: String, ownerGitOAuth: Boolean = false,
                          publicBase: String? = null, callerUid: Int? = null, callerPackage: String? = null,
                          sessionHeader: String? = null, localTransport: Boolean = false, ownerAsk: OwnerAsk? = null): JSONObject? =
        dispatcher.dispatch(raw, token, ownerGitOAuth, publicBase, callerUid, callerPackage, sessionHeader, localTransport, ownerAsk)

    /** Debuggable (CI emulator) builds only: files/gate-bypass lets the stateless QA scripts reach action tools. Never in release builds. */
    private fun gateBypassedForEmulatorQa(): Boolean =
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            java.io.File(filesDir, "gate-bypass").exists()

    /** Host-owned background-task verbs, advertised whether or not a signed core is present. */
    private val TASK_TOOLS: List<Triple<String, String, JSONObject>> = listOf(
        Triple("task_status", "Read a background task started with background=true: status running|done|failed|cancelled, plus its result or first error line. Scoped to the client that started it.",
            JSONObject().put("task_id", JSONObject().put("type", "string"))),
        Triple("code_wait", "Wait for a one-time code that arrives as a phone notification (an SMS-style text from the messaging app, a mail or a login notice) for a login YOU just started: service github|google|openai|cloudflare|appbot, timeoutMs up to 60000 (use background=true for long waits). Only an allowlisted source naming that service, inside the window, once, is accepted; the code is returned to this caller only and the notification is dismissed. Needs the owner's one-time Settings > Notification access switch (answers notification_access_required with that remedy until then).",
            JSONObject().put("service", JSONObject().put("type", "string")).put("timeoutMs", JSONObject().put("type", "integer"))),
        Triple("task_cancel", "Stop a background task started with background=true (only the client that started it). Completion arrives as an ai_recv notice, kind task_done or task_failed.",
            JSONObject().put("task_id", JSONObject().put("type", "string"))),
    )

    private fun toolList(): JSONArray {
        fun tool(name: String, desc: String, props: JSONObject = JSONObject()) = JSONObject()
            .put("name", name).put("description", desc)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props))
            .put("annotations", JSONObject()
                .put("readOnlyHint", name == "a11y_tree" || name == "a11y_find" || name == AccessibilityImeStatus.NAME || name in windowInventoryTools || MediaTools.NAMES.contains(name) || name == PcmProbePolicy.TOOL || (KakaoTools.NAMES.contains(name) && name != "kakao_open") || name == "saf_stat" || name == "app_list" || name == "core_status" || name == DictationLiveReport.TOOL)
                .put("destructiveHint", name == "a11y_click" || name == "a11y_type" || name == "global_action" || name == "wkappbot_cli" || name == "ime_type" || name == "ime_key" || StorageTools.DESTRUCTIVE.contains(name) || AppLaunchTools.DESTRUCTIVE.contains(name) || BrowserTools.DESTRUCTIVE.contains(name))
                // A click/typed input may affect any foreground app, including a public site.
                .put("openWorldHint", name != "a11y_tree" && name != "a11y_find" && name != AccessibilityImeStatus.NAME && name != "core_status" && name != DictationLiveReport.TOOL && name != PcmProbePolicy.TOOL))
        fun guardedTypeTool() = tool("a11y_type", "Set text on one editable node. Pass `ref` from a11y_snapshot, or an exact target (resource ID or content description) with packageName and windowId from a fresh inspection. If several nodes match, nothing is written: pass `ref` instead.", JSONObject()
            .put("text", JSONObject().put("type", "string"))
            .put("target", JSONObject().put("type", "string"))
            .put("packageName", JSONObject().put("type", "string"))
            .put("windowId", JSONObject().put("type", "integer")))
        val intType = { min: Int, max: Int -> JSONObject().put("type", "integer").put("minimum", min).put("maximum", max) }
        val inventory = tool("a11y_windows", "List Android-exposed app and keyboard windows across displays, with exact IDs, type, bounds and focus. No text, screenshots, or actions.")
        val windowTree = tool("a11y_window_tree", "Read the structure and editor capabilities of one exact visible window from a11y_windows. No text, keyboard suggestions, screenshots, or actions.",
            JSONObject().put("packageName", JSONObject().put("type", "string"))
                .put("displayId", intType(0, Int.MAX_VALUE)).put("windowId", intType(0, Int.MAX_VALUE))
                .put("maxNodes", intType(1, 600)).put("maxDepth", intType(0, WindowInventory.MAX_DEPTH))
        ).also { it.getJSONObject("inputSchema")
            .put("required", JSONArray(listOf("packageName", "displayId", "windowId")))
            .put("additionalProperties", false) }
        val imeStatusTool = tool(AccessibilityImeStatus.NAME, AccessibilityImeStatus.DESCRIPTION)
        val dictationTool = tool(DictationLiveReport.TOOL, DictationLiveReport.DESCRIPTION,
            JSONObject().put("limit", intType(0, DictationLiveReport.MAX_SENTENCES)))
        CoreHost.toolsListJson(applicationContext)?.let { cs -> runCatching { JSONArray(cs) }.getOrNull()?.let { arr ->
            for (i in arr.length() - 1 downTo 0) {
                val name = arr.optJSONObject(i)?.optString("name")
                if (name in windowInventoryTools || name in KakaoTools.NAMES || name in UPDATE_TOOLS || name in AppSettingsTools.names || name in WkadbTools.NAMES) arr.remove(i)
            }
            arr.put(inventory).put(windowTree)
            // APK update tools are host-owned; signed JS bundles cannot shadow them.
            (updateTools() + AppSettingsTools.schemas() + GitHubTools.schemas()).forEach { arr.put(it) }
            // The core supplies its own list; the in-app browser lives in the host, so append it.
            val have = (0 until arr.length()).map { arr.getJSONObject(it).optString("name") }.toSet()
            val guardIndex = (0 until arr.length()).firstOrNull { arr.getJSONObject(it).optString("name") == "a11y_type" }
            if (guardIndex == null) arr.put(guardedTypeTool()) else arr.put(guardIndex, guardedTypeTool())
            if ("core_status" !in have) arr.put(tool("core_status", "Report the active Android runtime version and origin"))
            BrowserTools.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            // Host-owned read-only tools the signed core does not know yet.
            (StorageTools.TOOLS.filter { it.first == "saf_stat" } + KakaoTools.TOOLS).filter { it.first !in have }
                .forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            MediaTools.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            if (AccessibilityImeStatus.NAME !in have) arr.put(imeStatusTool)
            if (DictationLiveReport.TOOL !in have) arr.put(dictationTool)
            // Host-owned app launch / intent tools: advertised next to the core's list so the parity table is true.
            AppLaunchTools.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            SpeakTool.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            MediaCodecPcmProbe.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            SessionTools.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            // wkadb_status / wkadb_create are host-owned: the shared decision path (default OFF).
            WkadbTools.schemas().forEach { arr.put(it) }
            TASK_TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(tool(n, d, p)) }
            A11yLlmTools.extendSchemas(arr)
            OutputBudget.extendSchemas(arr)
            A11yLlmTools.TOOLS.filter { it.first !in have }.forEach { (n, d, p) -> arr.put(llmTool(tool(n, d, p))) }
            return AiNotificationTools.addTools(arr)
        } }
        return AiNotificationTools.addTools(JSONArray().put(inventory).put(windowTree)
            .put(tool("core_status", "Report the active Android runtime version and origin"))
            .also { arr -> (updateTools() + AppSettingsTools.schemas() + GitHubTools.schemas()).forEach { arr.put(it) } }
            .also { arr -> TASK_TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .put(tool("wkappbot_cli", "Run a wkappbot command line (everything after `wkappbot`) on the phone AppBot, e.g. `a11y tree`, `a11y click \"Settings\"`, `a11y type <text> <target> <package> <window-id>`, `global back`, `skill search android a11y`. Accepts a string or an argv array. Bundled GitHub CLI: send an ARGV ARRAY [\"exec\",\"gh\",\"<args>...\"] (e.g. pr list, auth status, api ...); the harness judges it as a gh line before the app's bundled gh runs. Read-only dictation diagnostics: dictation status, model-status, review-status, archive-status. Owner Git `[\"git\",\"status\"]` reads enrollment progress without opening or clearing the login UI. To start a sector send an ARGV ARRAY with background true: [\"exec\",\"Agent.cmd\",\"--model\",\"agy\",\"--brief\",\"<text holding three wkappbot skill read lines, one of them the model's own reflection skill such as agy-root-reflection>\"]; it returns a task_id at once, read it with task_status, then the answer with ai_recv. A ChatGPT-plan sector (--model codex) that needs the owner's sign-in answers with one sign-in address; add --new-login after --model codex only to replace a waiting address with a fresh one (the old address stops working). Read-only usage: send an ARGV ARRAY [\"agent\",\"usage\"] or [\"exec\",\"Agent.cmd\",\"--usage\"] (optionally --model codex|agy, default codex): codex returns the server-reported Codex weekly/5h remainingPct, reset time and source, or status unverified with a reason and no percentage when no signed-in usage source answers, and carries an \"agy\" section beside those fields; --model agy returns the agy CLI's own quota (`antigravity usage --json`, weekly/5h per model group) plus local counters (starts/outcomes/agy_busy/429 backoff), with unmeasured items marked available:false. A standalone Claude Code CLI sector uses --model claude, claude-sonnet, claude-opus or claude-haiku with the same brief guard; it answers claude_not_installed until the binary is installed (and hooks_not_ready until the claude PreToolUse hook is wired), and an explicit opt-in [\"exec\", \"Agent.cmd\", \"--model\", \"claude\", \"--install\"] reads the npm registry metadata and returns a named reason when Anthropic publishes no Android native build (nothing is downloaded then).", JSONObject()
                .put("args", JSONObject().put("oneOf", JSONArray()
                    .put(JSONObject().put("type", "string"))
                    .put(JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))))))
            .put(tool("a11y_tree", "Dump the active window as a JSON tree"))
            .put(tool("a11y_find", "Find nodes by text, desc or id", JSONObject()
                .put("query", JSONObject().put("type", "string"))))
            .put(tool("a11y_click", "Click the first clickable node matching text", JSONObject()
                .put("query", JSONObject().put("type", "string"))))
            .put(guardedTypeTool())
            .put(tool("a11y_scroll", "Scroll the first scrollable node (or ref) one step; returns the fresh compact tree with usable refs and movedPx", JSONObject()
                .put("forward", JSONObject().put("type", "boolean"))))
            .put(tool("global_action", "System action: back, home, recents, notifications, quick_settings, power_dialog, lock_screen", JSONObject()
                .put("name", JSONObject().put("type", "string").put("enum", JSONArray(GLOBAL_ACTIONS)))))
            .put(tool("open_portal", "Open the official ChatGPT Plugins or OpenAI Platform Apps registration page", JSONObject()
                .put("url", JSONObject().put("type", "string")
                    .put("enum", JSONArray(listOf("https://chatgpt.com/plugins", "https://platform.openai.com/apps", "https://platform.openai.com/plugins"))))))
            .put(imeStatusTool)
            .put(dictationTool)
            .put(tool("ime_type", "Type text via AppBot IME (requires IME to be active keyboard)", JSONObject()
                .put("text", JSONObject().put("type", "string"))
                .put("compose", JSONObject().put("type", "boolean").put("default", false))))
            .put(tool("ime_key", "Send a key event via AppBot IME (ENTER, DEL, TAB, SPACE, BACK, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT) or a numeric keycode", JSONObject()
                .put("key", JSONObject().put("type", "string"))))
            .also { arr -> StorageTools.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> MediaTools.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> MediaCodecPcmProbe.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> AppLaunchTools.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> SpeakTool.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> SessionTools.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> WkadbTools.schemas().forEach { arr.put(it) } }
            .also { arr -> BrowserTools.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> KakaoTools.TOOLS.forEach { (n, d, p) -> arr.put(tool(n, d, p)) } }
            .also { arr -> A11yLlmTools.extendSchemas(arr) }
            .also { arr -> A11yLlmTools.TOOLS.forEach { (n, d, p) -> arr.put(llmTool(tool(n, d, p))) } })
    }

    /** Annotations for the LLM-oriented a11y tools: read-only for snapshot/wait, destructive for every action. */
    private fun llmTool(t: JSONObject): JSONObject {
        val name = t.optString("name")
        t.getJSONObject("annotations")
            .put("readOnlyHint", name in A11yLlmTools.READ_ONLY)
            .put("destructiveHint", name in A11yLlmTools.DESTRUCTIVE)
            .put("openWorldHint", name !in A11yLlmTools.READ_ONLY)
        return t
    }

    private fun imeStatusResult() = textResult(AccessibilityImeStatus.snapshot(applicationContext).toString(), false)

    /** ime_type / ime_key: independent of the a11y service; they need AppBot to be the selected keyboard. */
    private fun imeCall(name: String, a: JSONObject): JSONObject {
        val ime = AppBotImeService.instance
            ?: return textResult("{\"ok\":false,\"error\":\"AppBot IME is not the active keyboard; enable it in Settings and select it\"}", true)
        val out = if (name == "ime_type") ime.typeText(a.optString("text"), a.optBoolean("compose", false)) else ime.sendKey(a.optString("key"))
        return textResult(out, out.contains("\"ok\":false"))
    }

    private val windowInventoryTools = setOf("a11y_windows", "a11y_window_tree")

    private fun windowInventoryResult(): JSONObject {
        val inventory = WindowInventory.read()
        return textResult(inventory.toString(), inventory.has("error"))
    }

    private val UPDATE_TOOLS = setOf("apk_update_status", "apk_update_check", "apk_update_request")

    private fun updateTools(): List<JSONObject> = listOf(
        updateTool("apk_update_status", "Read the installed APK build and latest release/update status.", false),
        updateTool("apk_update_check", "Refresh official APK update metadata. Does not download or open installation.", false),
        updateTool("apk_update_request", "Prepare a specific published APK update and notify the owner. Android always requires the owner's final installation confirmation.", true)
    )
    private fun updateTool(name: String, description: String, request: Boolean): JSONObject {
        val properties = JSONObject()
        val required = JSONArray()
        if (request) {
            properties.put("versionCode", JSONObject().put("type", "integer").put("minimum", 1))
            properties.put("sha256", JSONObject().put("type", "string").put("pattern", "^[a-f0-9]{64}$"))
            required.put("versionCode").put("sha256")
        }
        return JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", properties)
                .put("required", required).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", name == "apk_update_status")
                .put("destructiveHint", request).put("openWorldHint", name != "apk_update_status"))
    }

    private val coreExportsCache = object { private var key: String? = null; private var value: Set<String> = emptySet()
        @Synchronized fun get(listed: String?): Set<String> { if (listed != key) { key = listed; value = CoreRoute.exportsOf(listed) }; return value } }

    private fun callTool(name: String, a: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?, ownerAsk: OwnerAsk? = null, screenMetaAllowed: Boolean = false): JSONObject {
        OwnerSignInPage.refusal(android.os.SystemClock.elapsedRealtime())?.let { return textResult(it, true) }
        // Version is host-owned: never let an old or hot-swapped core shadow its own identity.
        if (name == "core_status") return textResult(CoreHost.status(applicationContext)
            .put("shell", ShellTool.status(applicationContext))
            .put("runtimes", RuntimeHost.status(applicationContext))
            .put("refusedConnections", OAuthClientRules.refusedReport())
            .put("precheck", PrecheckStatus.read(applicationContext, dispatcher.activeTaskCount(), ProcBroker.activeProgramCount(), screenMetaAllowed))
            .toString(), false)
        // Core-first: an accessibility verb the core exports is answered by the core, not by the app's temporary copy (CoreRoute).
        if (CoreRoute.routable(name)) {
            val listed = CoreHost.toolsListJson(applicationContext)
            if (CoreRoute.routeToCore(name, coreExportsCache.get(listed))) {
                CoreHost.callTool(applicationContext, name, a.toString())?.let { s -> runCatching { JSONObject(s) }.getOrNull()?.let { return it } }
            }
        }
        if (name in UPDATE_TOOLS) {
            val ctx = applicationContext
            if (name != "apk_update_request" && a.length() != 0) return textResult("unexpected_arguments", true)
            if (name == "apk_update_status") return textResult(UpdateManager.statusJson(ctx).toString(), false)
            if (name == "apk_update_check") {
                val started = UpdateManager.checkMetadata(ctx)
                return textResult(UpdateManager.statusJson(ctx).put("accepted", started).toString(), !started)
            }
            val rawVersion = a.opt("versionCode")
            val hash = a.opt("sha256") as? String
            val version = when (rawVersion) {
                is Int -> rawVersion.toLong()
                is Long -> rawVersion
                else -> null
            }
            if (a.length() != 2 || version == null || hash == null) return textResult("invalid_arguments", true)
            val error = UpdateManager.requestFromMcp(ctx, version, hash)
            return textResult(UpdateManager.statusJson(ctx).put("accepted", error == null)
                .put("requestError", error ?: JSONObject.NULL).toString(), error != null)
        }
        if (name in AppSettingsTools.names) {
            val result = AppSettingsTools.call(applicationContext, name, a)
            return textResult(result.toString(), result.has("error"))
        }
        if (name == "a11y_windows") {
            if (a.length() != 0) return textResult("a11y_windows takes no arguments", true)
            return windowInventoryResult()
        }
        if (name == "a11y_window_tree") {
            val tree = WindowInventory.tree(a)
            return textResult(tree.toString(), tree.has("error"))
        }
        if (GitHubTools.owns(name)) {
            val argv = GitHubTools.argv(name, a) ?: return textResult("invalid_arguments", true)
            return callTool("wkappbot_cli", JSONObject().put("args", JSONArray(argv)), ownerGitOAuth, callerKey, controlReturn, ownerAsk)
        }
        var exec: ExecTool.Parsed? = null
        val coreArgs = if (name == "wkappbot_cli") {
            val raw = a.opt("args")
            val argv = argvOf(raw)
            if (argv.isEmpty()) return textResult("usage: wkappbot <command>", true)
            // No command form: answer with fixed text, so a path typed here is never echoed back by the core or "unsupported command".
            if (PcmProbePolicy.commandWords(argv) != null) return textResult("media_pcm_probe is an MCP tool; it has no command form", true)
            // Never pass credentials or extra inputs to the login harness.
            val gitLogin = argv.take(2) == listOf("git", "login")
            if (gitLogin && (raw !is JSONArray || raw.length() != 2 ||
                    (0 until raw.length()).any { raw.opt(it) !is String })) {
                return textResult("사용법: wkappbot git login (옵션이나 토큰 없음)", true)
            }
            // A typed gh: the floor judges the line as typed (a repository or ref deletion, a forced ref update), then it
            // becomes the app's own operation and takes the same road, locks and verdict as the github_* tool for it.
            if (argv.first() == "gh") {
                if (raw !is JSONArray || (0 until raw.length()).any { raw.opt(it) !is String })
                    return textResult("gh requires typed string argv", true)
                CoreCommandGate.ghRefusal(applicationContext, CoreCommandGate.cliLine(argv, null).removePrefix("wkappbot "))
                    ?.let { return textResult(it, true) }
                val own = GhShape.typed(argv) ?: return textResult("not available: this gh command is not one the app has", true)
                return callTool("wkappbot_cli", JSONObject().put("args", JSONArray(own)), ownerGitOAuth, callerKey, controlReturn, ownerAsk)
            }
            val shell = shCommand(raw)
            // exec bash -c "<cmd>": the harness judges the command text itself, exactly like `sh <cmd>`
            // python3 / node: the harness judges the code text; a script file is read here once and only that text runs
            exec = if (shell != null) null else when (val parsed = ExecTool.parse(argv)) {
                is ExecTool.Parsed.Script ->
                    ExecTool.load(parsed, ExecTool.workDir(applicationContext), applicationContext.dataDir, ExecTool.home(applicationContext.filesDir))
                else -> parsed
            }
            // `exec <name> [args...]`, not a shell or a runtime: a bundled tool first (`exec gh ...`, when this build
            // ships it), then a program in $HOME/bin — `<name>.wasm` with the WASI shim, else `<name>.js` / `<name>.mjs`
            // read and judged like any script file. No such file keeps the app launch.
            if (shell == null && exec == null) {
                val home = ExecTool.home(applicationContext.filesDir)
                val bundled = RuntimeHost.bundledTools(applicationContext).filterTo(HashSet()) { it in ExecTool.DIRECT_BUNDLED }
                exec = when (val bin = ExecTool.bin(argv, home, bundled) { wasmShimText(applicationContext) }) {
                    is ExecTool.Parsed.Script -> ExecTool.load(bin, ExecTool.workDir(applicationContext), applicationContext.dataDir, home)
                    else -> bin
                }
            }
            // A bundled tool runs as its own typed argv only (as a typed gh does): a string command is never split for it.
            if (exec is ExecTool.Parsed.Bundled && (raw !is JSONArray || (0 until raw.length()).any { raw.opt(it) !is String }))
                return textResult("exec ${exec.name} requires typed string argv", true)
            val execRun = exec as? ExecTool.Parsed.Run
            // The harness judges a bundled tool as its own line (`gh ...`), as `exec bash -c` does with its command text.
            val bundledLine = (exec as? ExecTool.Parsed.Bundled)?.let { ExecTool.bundledLine(it) }
            val judged = when (val e = exec) {
                is ExecTool.Parsed.Code -> ExecTool.guardedArgv(e)
                is ExecTool.Parsed.Wasm -> ExecTool.guardedWasmArgv(e)
                else -> argv
            }
            val shellText = shell ?: execRun?.command ?: bundledLine ?: when (val e = exec) {
                is ExecTool.Parsed.Code -> (listOf(e.code) + e.args).joinToString(" ")
                is ExecTool.Parsed.Wasm -> e.code
                else -> null
            }
            // A GitHub write is judged once, as its gh command (below): its JSON argv says nothing the gh line does not.
            val githubWrite = GitHubWriteTools.owns(argv) || GitHubReviewLifecycle.owns(argv)
            if (!githubWrite) CoreCommandGate.refusal(applicationContext, bundledLine ?: CoreCommandGate.cliLine(judged, shell ?: execRun?.command), shellText,
                if (shell != null) applicationContext.filesDir else ExecTool.workDir(applicationContext),
                allowDeniedOpen = shell != null || execRun != null)
                ?.let { return textResult(it, true) }
            // Every local file the judged node script loads is judged on its own, with the same gate, before anything runs.
            // Every GitHub write is also judged as the gh command that means the same, whole.
            val gh = GitHubWriteTools.parse(argv)?.let { GhShape.line(it.method, it.route, it.body) }
                ?: GitHubReviewLifecycle.parse(argv)?.let { GhShape.lifecycle(it.verb, it.repo, it.number) }
            gh?.let { line -> CoreCommandGate.ghRefusal(applicationContext, line)?.let { return textResult(it, true) } }
            // `exec gh ...` (the bundled GitHub CLI) is judged as that gh line at every length: the gh risk floor (a
            // repository or ref deletion, a forced ref update) runs before the bundled tool can start.
            if ((exec as? ExecTool.Parsed.Bundled)?.name == "gh") bundledLine?.let { line ->
                CoreCommandGate.ghRefusal(applicationContext, line)?.let { return textResult(it, true) }
            }
            // The same owner approval as the github_* tools: without it gh gets no sign-in, and a write asks the owner.
            (exec as? ExecTool.Parsed.Bundled)?.takeIf { it.name == "gh" }?.let { b ->
                // What can never run is refused first: nobody is asked to approve it.
                ExecGhAuth.argsRefusal(b.args)?.let { return textResult(ExecGhAuth.credentialAnswer(it).toString(), true) }
                when (ExecGhAuth.ownerGate(b.args, BuildConfig.OWNER_GIT_RELEASE && ownerGitOAuth)) {
                    ExecGhAuth.Gate.ASK_OWNER -> return ownerRefusal("GitHub writes require the paired owner repository connection", ownerAsk)
                    ExecGhAuth.Gate.WITH_SIGN_IN -> b.withSignIn = true
                    ExecGhAuth.Gate.WITHOUT_SIGN_IN -> Unit
                }
            }
            (exec as? ExecTool.Parsed.Code)?.let { code ->
                for (module in code.modules) {
                    val own = ExecTool.Parsed.Code(code.runtime, module.text)
                    CoreCommandGate.refusal(applicationContext, CoreCommandGate.cliLine(ExecTool.guardedArgv(own), null), module.text)
                        ?.let { return textResult(it, true) }
                }
            }
            // Dictation diagnostics use the existing ordinary tool + harness guards.
            // A misspelled or action-shaped command must not fall through to the core.
            if (argv.first().equals("dictation", ignoreCase = true)) {
                val scope = DictationStatus.Route.parse(raw, a.length())
                    ?: return textResult(DictationStatus.Route.USAGE, true)
                return textResult(dictationStatus(scope, DictationLiveReport.DEFAULT_SENTENCES).toString(), false)
            }
            // Reuse the host's APK tools when a client has not refreshed its named MCP tools.
            // Keep the same signed channel, owner opt-in and Android installation confirmation.
            if (argv.first() == "apk-update") {
                val method = when (argv.getOrNull(1)) {
                    "status" -> "apk_update_status"
                    "check" -> "apk_update_check"
                    "request" -> "apk_update_request"
                    else -> null
                }
                val expectedSize = if (method == "apk_update_request") 4 else 2
                if (method == null || argv.size != expectedSize || a.length() != 1) {
                    return textResult("usage: apk-update status|check|request <versionCode> <sha256>", true)
                }
                val params = if (method == "apk_update_request") {
                    val version = argv[2].toLongOrNull()
                        ?: return textResult("invalid_arguments", true)
                    if (version < 1 || !argv[3].matches(Regex("[0-9a-fA-F]{64}"))) {
                        return textResult("invalid_arguments", true)
                    }
                    JSONObject().put("versionCode", version).put("sha256", argv[3])
                } else JSONObject()
                return callTool(method, params, ownerGitOAuth, callerKey, controlReturn, ownerAsk)
            }
            if (argv.getOrNull(0).equals("a11y", ignoreCase = true) &&
                argv.getOrNull(1).equals("type", ignoreCase = true) && !FlowSteps.cliTargeted(argv)) {
                return cliTypeResult(argv)
            }
            if (argv.take(2) == listOf("cdp", "open")) {
                val route = BrowserOpenRoute.parse(argv)
                if (route == null || raw !is JSONArray || (0 until raw.length()).any { raw.opt(it) !is String }) {
                    val typed = raw is JSONArray && (0 until raw.length()).all { raw.opt(it) is String }
                    return textResult(BrowserOpenRoute.refusal(argv, typed), true)
                }
                return runCatching {
                    val result = BrowserController.openCdp(applicationContext, route, controlReturn)
                    textResult(result.toString(), result.has("error"))
                }.getOrElse { textResult(it.message ?: "브라우저를 열지 못했어요.", true) }
            }
            if (argv.firstOrNull() == "cdp" && argv.getOrNull(1) in CdpAdapter.VERBS) {
                val parsed = CdpAdapter.parse(argv)
                if (parsed == null || raw !is JSONArray || (0 until raw.length()).any { raw.opt(it) !is String }) {
                    return textResult(CdpAdapter.USAGE + " (typed argv)", true)
                }
                val result = CdpAdapter.run(applicationContext, parsed)
                return textResult(result.toString(), !result.optBoolean("ok"))
            }
            // `a11y click|type|scroll-to "phone:<package>#<name>"`: the line a recorded flow holds, also typed by hand
            if (FlowSteps.cliTargeted(argv)) return phoneStep(argv)
            // App launch changes Android state and must use the Android host that can verify
            // the resulting window. The JS core can return a terminal "unsupported" response.
            if (argv.take(2) == listOf("app", "launch")) {
                if (argv.size != 3) return textResult("usage: app launch <package-or-label>", true)
                return appLaunchCliResult(argv[2])
            }
            if (argv == listOf("app", "list")) {
                val out = AppLaunchTools.call(applicationContext, "app_list", JSONObject())!!
                return textResult(out, out.contains("\"ok\":false"))
            }
            // The GitHub sign-in is checked before any owner card: the owner is never asked to allow a write that cannot work.
            val signInTarget = GitHubWriteTools.parse(argv)?.repo ?: GitHubReviewLifecycle.parse(argv)?.repo
            val nativeGitWrite = argv.firstOrNull() == "git" &&
                argv.getOrNull(1) in setOf("branch-create", "file-write", "file-edit", "commit", "push")
            if ((signInTarget != null || nativeGitWrite) && raw is JSONArray && (0 until raw.length()).all { raw.opt(it) is String }) {
                signInRefusal(signInTarget, nativeGitWrite, ownerGitOAuth, ownerAsk)?.let { return it }
            }
            if (GitHubReviewLifecycle.owns(argv)) {
                if (!BuildConfig.OWNER_GIT_RELEASE || !ownerGitOAuth || raw !is JSONArray ||
                    (0 until raw.length()).any { raw.opt(it) !is String })
                    return ownerRefusal("GitHub PR changes require the paired owner repository connection and typed argv",
                        ownerAsk.takeIf { !ownerGitOAuth && raw is JSONArray })
                val query=GitHubReviewLifecycle.parse(argv) ?: return textResult("invalid_arguments",true)
                val reply=OwnerGitWorkspace.githubReviewLifecycle(applicationContext,query)
                return textResult(reply.toString(),reply.has("error")).also { if(!reply.has("error")) it.put("structuredContent",reply) }
            }
            if (GitHubReadRouter.owns(argv)) {
                GitHubAccountReads.refusal(argv, ownerAsk != null)?.let { return textResult(it, true) }
                val reply = GitHubReadRouter.call(argv, BuildConfig.OWNER_GIT_RELEASE, ownerGitOAuth, OwnerGitWorkspace.githubReads(applicationContext))
                return textResult(reply.toString(), reply.has("error")).also {
                    if (!reply.has("error") || GitHubReadRouter.isLog(argv)) it.put("structuredContent", reply)
                }
            }
            if (GitHubPendingTools.owns(argv)) return textResult(GitHubPendingTools.error(argv[3]).toString(), true)
            if (GitHubWriteTools.owns(argv)) {
                if (!BuildConfig.OWNER_GIT_RELEASE || !ownerGitOAuth)
                    return ownerRefusal("GitHub writes require the paired owner repository connection", ownerAsk)
                if (raw !is JSONArray || (0 until raw.length()).any { raw.opt(it) !is String })
                    return textResult("GitHub writes require typed string argv", true)
                val op = GitHubWriteTools.parse(argv) ?: return textResult("invalid_arguments", true)
                val reply = OwnerGitWorkspace.githubWrite(applicationContext, op)
                return textResult(reply.toString(), reply.has("error")).also {
                    if (!reply.has("error")) it.put("structuredContent", reply)
                }
            }
            if (argv.take(2) == listOf("git", "actions")) {
                val reply = PublicSdkActions.call(argv)
                return textResult(reply.toString(), !reply.optBoolean("ok"))
            }
            if (argv.firstOrNull() == "git" &&
                argv.getOrNull(1) in setOf("login", "status", "use", "branch-create", "file-write", "file-edit", "commit", "push")) {
                if (!BuildConfig.OWNER_GIT_RELEASE || !ownerGitOAuth) {
                    return ownerRefusal("Git changes require owner opt-in and the paired fixed Device Bridge OAuth connection", ownerAsk)
                }
                if (raw !is JSONArray || raw.length() !in 2..5 || (0 until raw.length()).any { raw.opt(it) !is String }) {
                    return textResult("Git changes require typed string argv", true)
                }
                val reply = OwnerGitWorkspace.call(applicationContext, argv) { resolved ->
                    CoreCommandGate.validate(applicationContext, CoreCommandGate.cliLine(resolved, null)) == null
                }
                return textResult(reply.toString(), !reply.optBoolean("ok"))
            }
            // Deliver exactly the guarded argv to the core; preserve an existing raw sh command unchanged.
            if (shell == null) JSONObject(a.toString()).put("args", JSONArray(argv)) else a
        } else a

        if (name == AccessibilityImeStatus.NAME) return imeStatusResult()
        if (name == DictationLiveReport.TOOL) {
            val limit = DictationLiveReport.limit(a) ?: return textResult("dictation_status takes only an integer limit", true)
            return textResult(dictationStatus(DictationStatus.Route.ALL, limit).toString(), false)
        }
        // A call that names its exact node identity (text, target, packageName, windowId) takes the exact-identity write with readback. Every other
        // a11y_type call (a ref, a package, a unique target) takes A11yLlmTools: a unique match types, several matches answer "pass ref from a11y_snapshot".
        if (name == "a11y_type" && !a.has("ref") && NodeTextWrite.parse(a) != null) return guardedNodeWrite(a)

        // Host-owned tools first: the core answers "unknown tool" for names it does not know.
        WkadbTools.call(applicationContext, name, a)?.let { j -> return textResult(j.toString(), !j.optBoolean("ok", false)) }
        BrowserTools.call(applicationContext, name, a, controlReturn)?.let { return textResult(it, it.contains("\"ok\":false")) }
        KakaoTools.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        // app_list / app_launch / intent and speak are host tools the signed core does not know: they must answer before it does.
        AppLaunchTools.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        SpeakTool.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        // media_list / media_read are host tools too: behind the core they answered "unknown tool"
        MediaTools.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        // media_pcm_probe is a host tool too (PR #1480): answer it before the signed core does.
        MediaCodecPcmProbe.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        SessionTools.call(SessionLogs.root(applicationContext), name, a, CallerScope.current())?.let { j ->
            // session_pull gate:true also starts the app gate with the same pairing (scope gate.answer); gate:false stops it and clears the stored token
            if (name == "session_pull" && a.has("gate")) j.put("gate", if (a.optBoolean("gate")) GateClient.start(applicationContext, a.optString("baseUrl"), a.optString("token")) else GateClient.stop(applicationContext))
            return textResult(j.toString(), !j.optBoolean("ok"))
        }
        if (name == "a11y_screenshot") return A11yLlmTools.screenshotResult(a)
        A11yLlmTools.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        if (name == "saf_stat" || name == "saf_write") {
            // SAF is a host contract. Do not let the embedded core shadow the host's write verification.
            val out = StorageTools.call(applicationContext, name, a)
                ?: return textResult("Android storage tool unavailable", true)
            val ok = runCatching { JSONObject(out).optBoolean("ok", false) }.getOrDefault(false)
            return textResult(out, !ok)
        }
        if (name == "wkappbot_cli") {
            val argv = argvOf(a.opt("args"))
            if (argv == listOf("a11y", "windows")) return windowInventoryResult()
            if (argv == listOf("ime", "status")) return imeStatusResult()
            if (argv == listOf("version") || argv == listOf("--version")) {
                val version = CoreCommandGate.readVersion(applicationContext)
                    ?: return textResult("Unable to read the guarded core version.", true)
                return textResult("appbot-android ${DeviceChecks.appVersionName(this)}; core $version " +
                    "(host API ${CoreHost.status(applicationContext).getInt("hostApi")})", false)
            }
            // Verbs only the host can run (WebView, accessibility node) must not be shadowed by the core's own wkappbot_cli.
            when (argv.getOrNull(0)?.lowercase()) {
                "browser" -> return BrowserTools.cli(applicationContext, argv, controlReturn).let { textResult(it, it.contains("\"ok\":false")) }
                // exec bash -c "<cmd>" (harness-gated above), exec gh ... (bundled, harness-gated above), exec <package|label> / $HOME/bin/<name>: host-run, the core answers "unsupported command" for exec
                "exec" -> return execCli(argv, exec)
                "youtube" -> if (argv.getOrNull(1)?.lowercase() == "skip") {
                    val svc = AppBotA11yService.instance
                        ?: return textResult("Accessibility service is not enabled. Enable WKAppBot in Settings > Accessibility.", true)
                    val how = svc.clickSkipAd()
                    return textResult(if (how != null) "{\"ok\":true,\"pressed\":\"$how\"}" else "{\"ok\":false,\"error\":\"no skip-ad button in the active window\"}", how == null)
                }
            }
        }
        CoreHost.callTool(applicationContext, name, coreArgs.toString())?.let { s -> runCatching { JSONObject(s) }.getOrNull()?.let { return it } }
        if (name == "ime_type" || name == "ime_key") return imeCall(name, a)
        StorageTools.call(applicationContext, name, a)?.let { return textResult(it, it.contains("\"ok\":false")) }
        if (name == "wkappbot_cli" && argvOf(a.opt("args")).getOrNull(0)?.lowercase() == "browser")
            return BrowserTools.cli(applicationContext, argvOf(a.opt("args")), controlReturn).let { textResult(it, it.contains("\"ok\":false")) }
        val svc = AppBotA11yService.instance
            ?: return textResult("Accessibility service is not enabled. Enable WKAppBot in Settings > Accessibility.", true)
        if (name == "wkappbot_cli") return runCli(svc, a.opt("args"))
        when (name) {
            "a11y_click" -> {
                val q = a.optString("query")
                return boolResult(svc.clickByText(q), "no clickable match for: $q")
            }
            "a11y_scroll" -> return boolResult(svc.scroll(a.optBoolean("forward", true)), "no scrollable node")
            "global_action" -> return globalActionResult(svc, a.optString("name"))
            "open_portal" -> return boolResult(svc.openPortal(a.optString("url")), "invalid url")
        }
        val ok: Any = when (name) {
            "a11y_tree" -> svc.dumpTree()
            "a11y_find" -> svc.findByText(a.optString("query"))
                ?: return textResult(NO_ACTIVE_A11Y_WINDOW, true)
            else -> return textResult("unknown tool: $name", true)
        }
        return textResult(ok.toString(), false)
    }

    /** A boolean a11y action is `isError` on false, with a reason -- never a bare "false" that looks like success. */
    private fun boolResult(ok: Boolean, failReason: String) = textResult(if (ok) "true" else failReason, !ok)

    private fun globalActionResult(svc: AppBotA11yService, name: String): JSONObject {
        if (name !in GLOBAL_ACTIONS) return textResult("unknown action: $name", true)
        return boolResult(svc.globalAction(name), "global action failed: $name")
    }

    /** Tokenise a command line like a shell (quotes group words); argv arrays pass through. */
    private fun argvOf(raw: Any?): List<String> = McpArgs.argvOf(raw)

    /** The shell command text after a leading "sh" verb, taken verbatim (not re-tokenised by
     *  argvOf) so the command's own quoting/pipes/redirects survive -- or null when `raw` is not
     *  an "sh ..." call. A JSONArray form still has each element rejoined with one space, same as
     *  every other multi-word verb in this file; only the single-string form is kept byte-exact. */
    private fun shCommand(raw: Any?): String? {
        if (raw is JSONArray) {
            if (raw.length() == 0 || raw.optString(0).lowercase() != "sh") return null
            return (1 until raw.length()).joinToString(" ") { raw.optString(it) }
        }
        val s = raw?.toString()?.trim() ?: return null
        return when {
            s.equals("sh", ignoreCase = true) -> ""
            s.length >= 3 && s.substring(0, 2).equals("sh", ignoreCase = true) && s[2].isWhitespace() -> s.substring(3).trim()
            else -> null
        }
    }

    /** `packageName` when the token looks like one (has a dot), else `label` -- same heuristic for
     *  "app launch" and "exec". */
    private fun appLaunchArg(target: String) =
        JSONObject().put(if (target.contains('.')) "packageName" else "label", target)

    private fun phoneStep(argv: List<String>): JSONObject {
        val (tool, args) = PhoneSteps.call(argv)
            ?: return textResult("usage: a11y click|scroll-to \"phone:<package>#<name>\" | a11y type \"phone:<package>#<field>\" <text> [--launch]", true)
        if ("--launch" in argv) {
            val launched = appLaunchCliResult(args.getString("package"))
            if (launched.optBoolean("isError")) return launched
            // a cold start takes a moment: wait for the target before acting on it
            val svc = AppBotA11yService.instance
            val (pkg, target) = FlowSteps.target(argv[2])!!
            val end = android.os.SystemClock.uptimeMillis() + 10_000
            while (svc != null && android.os.SystemClock.uptimeMillis() < end &&
                A11yLlmTools.missing(svc, pkg, target, argv[1] == "type") != null) Thread.sleep(250)
        }
        val out = A11yLlmTools.call(applicationContext, tool, args)
            ?: return textResult("Accessibility service is not enabled. Enable WKAppBot in Settings > Accessibility.", true)
        return textResult(out, out.contains("\"ok\":false"))
    }

    private fun appLaunchCliResult(target: String): JSONObject {
        if (target.isBlank()) return textResult("usage: app launch <package-or-label> (or: exec <package-or-label>)", true)
        val out = AppLaunchTools.call(applicationContext, "app_launch", appLaunchArg(target))!!
        return textResult(out, out.contains("\"ok\":false"))
    }

    /** `exec bash -c <cmd>` runs the (already harness-approved) command; `exec <package|label>` launches the app. */
    private fun execCli(argv: List<String>, ex: ExecTool.Parsed?): JSONObject = when (ex) {
        is ExecTool.Parsed.Run -> {
            val out = ExecTool.run(this, ex.command)
            val ok = try { JSONObject(out).optBoolean("ok", false) } catch (_: Exception) { false }
            textResult(out, !ok)
        }
        is ExecTool.Parsed.Refuse -> textResult(ex.message, true)
        is ExecTool.Parsed.Code -> ExecTool.run(this, ex).let { textResult(it.toString(), !it.optBoolean("ok")) }
        is ExecTool.Parsed.Wasm -> ExecTool.runWasm(this, ex).let { textResult(it.toString(), !it.optBoolean("ok")) }
        is ExecTool.Parsed.Bundled -> ExecTool.runBundled(this, ex).let { textResult(it.toString(), !it.optBoolean("ok")) }
        // a script file is loaded (or refused) before the gate; one that was not never runs
        is ExecTool.Parsed.Script -> textResult("exec: the script was not judged; nothing was run", true)
        null -> appLaunchCliResult(argv.getOrNull(1).orEmpty())
    }

    /** The WASI preview1 JS shim shipped in the APK (`wasm/run_wasi_shim.js`); null when this build has none. */
    private fun wasmShimText(ctx: Context): String? = runCatching {
        ctx.assets.open(ExecTool.WASM_SHIM_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()

    /** wkappbot_cli: one tool, same argument shape as the Windows CLI; dispatches to the existing handlers. */
    private fun runCli(svc: AppBotA11yService, raw: Any?): JSONObject {
        shCommand(raw)?.let { cmd ->
            val out = ShellTool.run(this, cmd)
            val ok = try { JSONObject(out).optBoolean("ok", false) } catch (_: Exception) { false }
            return textResult(out, !ok)
        }
        val argv = argvOf(raw)
        val rest = argv.drop(2).joinToString(" ")
        val head = argv.getOrNull(0)?.lowercase()
        when (head to argv.getOrNull(1)?.lowercase()) {
            "a11y" to "click" -> return boolResult(svc.clickByText(rest), "no clickable match for: $rest")
            "a11y" to "type" -> return cliTypeResult(argv)
            "a11y" to "scroll" -> return boolResult(svc.scroll(argv.getOrNull(2)?.lowercase() != "back"), "no scrollable node")
            "global" to argv.getOrNull(1)?.lowercase() -> return globalActionResult(svc, argv.getOrNull(1).orEmpty())
            "portal" to argv.getOrNull(1)?.lowercase() -> return boolResult(svc.openPortal(argv.getOrNull(1).orEmpty()), "invalid url")
            "youtube" to "skip" -> {
                val how = svc.clickSkipAd()
                return textResult(if (how != null) "{\"ok\":true,\"pressed\":\"$how\"}" else "{\"ok\":false,\"error\":\"no skip-ad button in the active window\"}", how == null)
            }
            "app" to "launch" -> return appLaunchCliResult(argv.getOrNull(2).orEmpty())
        }
        if (head == "exec") return appLaunchCliResult(argv.getOrNull(1).orEmpty())
        val ok: Any = when (head to argv.getOrNull(1)?.lowercase()) {
            "a11y" to "tree" -> svc.dumpTree()
            "a11y" to "find" -> svc.findByText(rest)
                ?: return textResult(NO_ACTIVE_A11Y_WINDOW, true)
            else -> return textResult(
                if (head == "skill")
                    "skill search|read|list is answered by the gateway (/skills/mcp or /mcp); update the gateway if you see this."
                else "unsupported command: ${argv.joinToString(" ")} (the core is not loaded). The app answers: ${HostCliVerbs.LINES.joinToString("; ")}", true)
        }
        return textResult(ok.toString(), false)
    }

    /** `a11y type <text> <target> <package> <windowId>` is the exact-identity write; `a11y type <text> [target]` types into the unique match (several: asks for a ref). */
    private fun cliTypeResult(argv: List<String>): JSONObject {
        val full = NodeTextWrite.cli(argv)
        if (NodeTextWrite.parse(full) != null) return guardedNodeWrite(full)
        if (argv.size !in 3..4) return textResult("${NodeTextWrite.CLI_USAGE}  (or: a11y type <text> [target])", true)
        val a = JSONObject().put("text", argv[2])
        argv.getOrNull(3)?.let { a.put("target", it) }
        val out = A11yLlmTools.call(applicationContext, "a11y_type", a) ?: return textResult("a11y_type is unavailable", true)
        return textResult(out, out.contains("\"ok\":false"))
    }

    private fun guardedNodeWrite(a: JSONObject): JSONObject {
        val result = performNodeTextWrite(AppBotA11yService.instance, a)
        return textResult(result.json(), !result.ok)
    }

    private fun textResult(text: String, isError: Boolean) = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", isError)

    private fun result(id: Any, r: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r)

    private fun error(id: Any, code: Int, msg: String) = JSONObject().put("jsonrpc", "2.0").put("id", id)
        .put("error", JSONObject().put("code", code).put("message", msg))
}
