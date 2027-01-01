package kr.kivilab.appbot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kr.kivilab.appbot.ui.AiNotificationDraft
import kr.kivilab.appbot.ui.AiNotificationsScreen
import kr.kivilab.appbot.ui.DictationAutoStartup
import kr.kivilab.appbot.ui.DictationEngineOta
import kr.kivilab.appbot.ui.DictationRecordsScreen
import kr.kivilab.appbot.ui.ChecklistRowUi
import kr.kivilab.appbot.ui.ConsentScreen
import kr.kivilab.appbot.ui.PlayDisclosureScreen
import kr.kivilab.appbot.ui.ActivityInterventionScreen
import kr.kivilab.appbot.ui.FullscreenSlotScreen
import kr.kivilab.appbot.ui.HomeScreen
import kr.kivilab.appbot.ui.HomeSdkTabs
import kr.kivilab.appbot.ui.SessionUi
import kr.kivilab.appbot.ui.UpdateCard
import kr.kivilab.appbot.ui.settingsItems
import kr.kivilab.appbot.ui.TokenUi
import kr.kivilab.appbot.ui.theme.AppBotTheme
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    /** Home's 고급 설정 section: collapsed by default, kept open across the AI-notifications round trip. */
    private var homeAdvancedOpen by mutableStateOf(false)
    private enum class Screen { PLAY_DISCLOSURE, CONSENT, HOME, AI_NOTIFICATIONS, DICTATION_RECORDS, ACTIVITY_SLOT, ACTIVITY_SESSION }

    companion object {
        /** True while MainActivity is the top resumed activity; app_focus polls it to prove AppBot really came to the front. */
        @Volatile var topResumed = false
        /** Display of MainActivity's window while it is top resumed: 0 = phone screen, DeX/external displays are other ids. */
        @Volatile var topResumedDisplay = Display.INVALID_DISPLAY
        private const val KEY_DISCLOSURE_SHOWN = "disclosure_shown"
        private const val KEY_PLAY_DISCLOSURE_ACCEPTED = "play_disclosure_accepted"
        private const val KEY_CODE_ASKED = "code_asked"
        private const val KEY_NOTIF_REQUESTED = "notif_permission_requested"
        private const val KEY_FIRST_SETUP_OPENED = "first_setup_screen_opened"
        private const val REQ_NOTIFICATIONS = 1001
        private const val TICK_MS = 500L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var ticking = false
    private val firstSetup = FirstSetupAttempt()
    private var firstSetupScheduled = false
    private val firstSetupRunnable = Runnable {
        firstSetupScheduled = false
        val prefs = getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        val eligible = screen == Screen.HOME && !isFinishing && !isDestroyed &&
            prefs.getBoolean(KEY_DISCLOSURE_SHOWN, false) &&
            !prefs.getBoolean(KEY_FIRST_SETUP_OPENED, false) && !playDisclosurePending() &&
            GitHubOwnerPrompt.request.value == null
        if (firstSetup.dispatch(eligible, topResumed && hasWindowFocus(), ::launchFirstMissingPermissionScreen)) {
            prefs.edit().putBoolean(KEY_FIRST_SETUP_OPENED, true).apply()
        }
    }

    // --- Compose state: a plain field `by mutableStateOf(...)` works outside @Composable code
    // too (property-delegate operators from androidx.compose.runtime), so the rest of this class
    // stays as direct and readable as the View-based version it replaces -- just writing these
    // fields is what drives recomposition, no separate ViewModel needed for an app this small.
    private var screen by mutableStateOf(Screen.HOME)
    /** Full-screen slot browser / session intervention opened by double-tapping a home activity card. */
    private var activitySlot by mutableStateOf(1)
    private var activitySessionKey by mutableStateOf("")
    private var dictationForeground by mutableStateOf(false)
    private val notificationDraft = AiNotificationDraft()
    private var homeTextVisible by mutableStateOf(false)
    private var a11yEnabled by mutableStateOf(false)
    private var batteryExempt by mutableStateOf(false)
    private var notifGranted by mutableStateOf(false)
    private var installUnknownApps by mutableStateOf(false)
    private var overlayGranted by mutableStateOf(false)
    private var mcpRunning by mutableStateOf(false)
    private var unpairedActivity by mutableStateOf(UnpairedToolPresence.Snapshot())
    private var deviceBridgeEnabled by mutableStateOf(false)
    private var deviceBridgeState by mutableStateOf("OFF")
    private var deviceBridgeId by mutableStateOf("")
    private var deviceBridgeError by mutableStateOf<String?>(null)
    private var chatGptPairingCode by mutableStateOf<String?>(null)
    private var chatGptPairingSeconds by mutableStateOf(0L)
    private var updateLatestVersionName by mutableStateOf<String?>(null)
    private var updateLatestVersionCode by mutableStateOf<Long?>(null)
    private var updateLastError by mutableStateOf<String?>(null)
    private var updateInstallPhase by mutableStateOf(UpdateManager.InstallPhase.IDLE)
    private var updateDownloadPercent by mutableStateOf(0)
    private var mcpInstallEnabled by mutableStateOf(false)
    private var tokens by mutableStateOf<List<ClientRegistry.TokenEntry>>(emptyList())
    private var sessions by mutableStateOf<List<SessionUi>>(emptyList())
    private var eyeOverlayRunning by mutableStateOf(false)
    private var skipAdEnabled by mutableStateOf(false)
    private var skipAdPressCount by mutableStateOf(0)
    private var restrictedSettingsAllowed by mutableStateOf(false)

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        codeGate = PairingCodeGate(LockPrompt(savedInstanceState?.getString(KEY_CODE_ASKED))) { ChatGptOAuth.generatePairingCode() }
        ClientSessions.ensureAtLeastOne(this)
        screen = if (playDisclosurePending()) {
            Screen.PLAY_DISCLOSURE // Google Play build: the prominent accessibility disclosure comes first, before anything else
        } else if (getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DISCLOSURE_SHOWN, false)) {
            Screen.HOME
        } else {
            Screen.CONSENT
        }
        // a recreated screen gets its old launch intent again: what that launch forced has already happened
        applyDebugIntentOverrides(intent, firstCreation = savedInstanceState == null)
        requestSlotFromNotification(intent)
        BrowserSlotNotifications.sweepOrphans(this)
        scheduleUpdateChecks()
        GateClient.resume(this) // the app gate, when the owner turned it on earlier
        // Automatic path prepares a verified cache and ordinary notice only.
        UpdateManager.checkNow(this, automatic = !(DeviceChecks.isDebugBuild(this) &&
            intent.hasExtra("debug_update_base_url")) || (DeviceChecks.isDebugBuild(this) &&
            intent.getBooleanExtra("debug_update_automatic_stage", false)))
        scheduleCoreUpdateChecks()
        scheduleDictationEngineUpdateChecks()
        // Delayed, not fired straight from onCreate: this check's own network timeout (CoreHost's
        // 8s connect / 15s read) would otherwise run concurrently with UpdateManager's own
        // just-above and with the UI still settling from a cold start -- extra thread/socket
        // contention right when a CI emulator is already tightest on resources.
        mainHandler.postDelayed({ CoreHost.checkNowAsync(this) }, 5000)
        // Signed dictation-engine data (Rank15 bank + policy): data only, no APK reinstall.
        mainHandler.postDelayed({ DictationEngineOta.checkNowAsync(this) }, 8000)
        refreshAll()
        // A same-signer update kills this process and its foreground service.
        // Restore only the owner's previously enabled fixed bridge.
        if (DeviceBridge.ownerEnabled(this) && McpServer.instance == null) {
            startForegroundService(Intent(this, McpServer::class.java))
        }

        DictationAutoStartup.initializeBeforeComposition() // Compose state must exist before the first snapshot.
        setContent {
            DictationAutoStartup.Run(
                this@MainActivity,
                dictationForeground && screen != Screen.CONSENT && screen != Screen.PLAY_DISCLOSURE,
            )
            val shownScreen = screen.name
            androidx.compose.runtime.SideEffect { OwnPage.current.report(OwnPage.SCREEN, shownScreen) }
            AppBotTheme {
                androidx.compose.runtime.SideEffect {
                    val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
                    if (chatGptPairingCode != null) window.addFlags(secure) else window.clearFlags(secure)
                }
                Surface(modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                    when (screen) {
                        Screen.PLAY_DISCLOSURE -> PlayDisclosureScreen(
                            onAgree = {
                                getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PLAY_DISCLOSURE_ACCEPTED, true).apply()
                                screen = if (getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DISCLOSURE_SHOWN, false)) Screen.HOME else Screen.CONSENT
                            },
                            onDecline = { finishAffinity() },
                        )
                        Screen.CONSENT -> ConsentScreen(
                            onContinue = ::acknowledgeConsent,
                        )
                        Screen.HOME -> HomeSdkTabs(this@MainActivity, onLeaveGuide = ::cancelFirstSetup) { HomeScreen(
                            a11yEnabled = a11yEnabled,
                            onA11yRowClick = { openAccessibilityDetailsSettings() },
                            a11yWizardRestrictedDone = restrictedSettingsAllowed,
                            onA11yWizardRestricted = ::openAppInfoSettings,
                            onA11yWizardEnable = ::openAccessibilityDetailsSettings,
                            mcpRunning = mcpRunning,
                            onMcpToggle = ::onMcpToggle,
                            eyeOverlayRunning = eyeOverlayRunning,
                            onEyeOverlayToggle = ::onEyeOverlayToggle,
                            checklistRows = buildChecklistRows(),
                            connectedAis = connectedAiNames(),
                            unpairedCount = unpairedActivity.count,
                            unpairedLatestAgeSeconds = unpairedActivity.latestAgeSeconds,
                            versionName = DeviceChecks.appVersionName(this@MainActivity),
                            updateLatestVersionName = updateLatestVersionName,
                            updateLastError = updateLastError,
                            onReviewConsent = { cancelFirstSetup(); screen = Screen.CONSENT },
                            advancedOpen = homeAdvancedOpen,
                            onAdvancedOpenChange = { homeAdvancedOpen = it },
                            homeTextVisible = homeTextVisible,
                            notificationDraft = notificationDraft,
                            onOpenDictation = { cancelFirstSetup(); screen = Screen.DICTATION_RECORDS },
                            onOpenSlotFullscreen = { slot ->
                                activitySlot = slot
                                BrowserController.markSlotUsed(slot)
                                screen = Screen.ACTIVITY_SLOT
                            },
                            onOpenSessionFullscreen = { key ->
                                activitySessionKey = key
                                screen = Screen.ACTIVITY_SESSION
                            },
                            updateCard = {
                                UpdateCard(
                                    installedVersionCode = UpdateManager.installedVersionCode(this@MainActivity),
                                    latestVersionCode = updateLatestVersionCode,
                                    installPhase = updateInstallPhase,
                                    downloadPercent = updateDownloadPercent,
                                    errorText = updateLastError,
                                    onInstall = ::onInstallUpdate,
                                    onRecheck = ::onRecheckUpdate,
                                    mcpInstallEnabled = mcpInstallEnabled,
                                    onMcpInstallChanged = { enabled ->
                                        UpdateManager.setMcpInstallEnabled(this@MainActivity, enabled)
                                        refreshAll()
                                    },
                                )
                            },
                            settingsContent = {
                                settingsItems(
                                    onOpenAiNotifications = { cancelFirstSetup(); screen = Screen.AI_NOTIFICATIONS },
                                    chatGptPairingCode = chatGptPairingCode,
                                    chatGptPairingSeconds = chatGptPairingSeconds,
                                    onGenerateChatGptCode = ::askForChatGptCode,
                                    onCopyChatGptCode = ::copyChatGptCode,
                                    onRevokeChatGpt = ::revokeChatGpt,
                                    deviceBridgeEnabled = deviceBridgeEnabled,
                                    deviceBridgeState = deviceBridgeState,
                                    deviceBridgeId = deviceBridgeId,
                                    deviceBridgeError = deviceBridgeError,
                                    onDeviceBridgeToggle = ::onDeviceBridgeToggle,
                                    onCopyDeviceBridgeKey = ::copyDeviceBridgeKey,
                                    endpoint = "http://127.0.0.1:${McpServer.PORT}/mcp",
                                    eventsEndpoint = "http://127.0.0.1:${McpServer.PORT}/mcp/events",
                                    tokens = tokens.map { TokenUi(it.id, it.name, ClientSessions.freshSecret(it.id), OwnerWrite.consent(this@MainActivity).allowed(it.id)) },
                                    onCopyToken = ::copyToken,
                                    onAddToken = ::addToken,
                                    onRevokeToken = ::revokeToken,
                                    onRotateToken = ::rotateToken,
                                    onRevokeOwnerWrite = ::revokeOwnerWrite,
                                    sessions = sessions,
                                    skipAdEnabled = skipAdEnabled,
                                    skipAdPressCount = skipAdPressCount,
                                    onSkipAdToggle = ::onSkipAdToggle,
                                )
                            },
                        ) }
                        Screen.AI_NOTIFICATIONS -> AiNotificationsScreen(notificationDraft, homeTextVisible, onBack = {
                            notificationDraft.text = ""
                            notificationDraft.peerId = null
                            screen = Screen.HOME
                        })
                        Screen.DICTATION_RECORDS -> DictationRecordsScreen(homeTextVisible, notificationDraft, onBack = { screen = Screen.HOME })
                        Screen.ACTIVITY_SLOT -> FullscreenSlotScreen(this@MainActivity, activitySlot, onBack = { screen = Screen.HOME })
                        Screen.ACTIVITY_SESSION -> ActivityInterventionScreen(activitySessionKey, onBack = { screen = Screen.HOME })
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CODE_ASKED, codeGate.prompt.askedFor)
    }

    override fun onResume() {
        super.onResume()
        dictationForeground = true
        topResumed = true
        topResumedDisplay = windowDisplayId()
        homeTextVisible = true
        OwnPage.current.secure = { window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0 }
        OwnPage.current.report(OwnPage.RESUMED, true)
        AppReplacedReceiver.clearRelaunchPending(this)
        // The update button opens Settings' "install unknown apps" screen when that permission is
        // missing (see onInstallUpdate); refreshAll() below re-reads the real permission state, so
        // this resumes the install the owner was already trying to do, rather than leaving it
        // stuck at AWAITING_PERMISSION until they notice and tap the button again.
        val resumingInstall = UpdateManager.consumeExplicitPermissionReturn(this)
        refreshAll()
        if (resumingInstall) UpdateManager.installNow(this)
        startTicking()
        firstSetup.resume()
        scheduleFirstSetup()
    }

    // Android 10+ also reports focus changes between visible split-screen / DeX activities.
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        topResumed = isTopResumedActivity
        topResumedDisplay = if (isTopResumedActivity) windowDisplayId() else Display.INVALID_DISPLAY
        if (isTopResumedActivity) scheduleFirstSetup()
        else {
            unscheduleFirstSetup()
            BrowserController.appLostFocus(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) scheduleFirstSetup() else unscheduleFirstSetup()
    }

    override fun onStop() {
        cancelFirstSetup()
        super.onStop()
        // Android 8/9 lack top-resumed callbacks. Don't release just for a window/IME popup.
        if (android.os.Build.VERSION.SDK_INT < 29) BrowserController.appLostFocus(this)
    }

    override fun onDestroy() {
        cancelFirstSetup()
        super.onDestroy()
    }

    override fun onPause() {
        firstSetup.pause()
        unscheduleFirstSetup()
        dictationForeground = false
        super.onPause()
        topResumed = false
        topResumedDisplay = Display.INVALID_DISPLAY
        homeTextVisible = false
        OwnPage.current.report(OwnPage.RESUMED, false)
        ticking = false
        mainHandler.removeCallbacksAndMessages(null)
    }

    // singleTask routes a later launch here instead of a fresh onCreate; CI's debug-only overrides
    // (see applyDebugIntentOverrides) need both paths to actually reach the running Activity. The
    // recheck only fires when THIS intent actually carries that override -- an ordinary reopen
    // (launcher icon, task switcher, or this activity's own "return to Home" after dismissing a
    // dialog) must not silently re-run check/download/install-prompt every single time; onCreate,
    // onResume's AWAITING_PERMISSION resume, the daily WorkManager and the Settings button already
    // cover every real update-check trigger.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // browser_need_human on slot 2..9 asks the home tab strip for that numbered tab: never stays off Home.
        // Consumed once (removed) so a rotation/recreate with the same intent does not jump back to Home again.
        if (intent.hasExtra(BrowserController.EXTRA_SLOT)) {
            if (screen != Screen.CONSENT && screen != Screen.PLAY_DISCLOSURE) screen = Screen.HOME
            intent.removeExtra(BrowserController.EXTRA_SLOT)
        }
        val hasDebugUpdateOverride = intent.hasExtra("debug_update_base_url")
        applyDebugIntentOverrides(intent)
        if (hasDebugUpdateOverride && DeviceChecks.isDebugBuild(this)) {
            if (intent.getBooleanExtra("debug_update_metadata_only", false)) UpdateManager.checkMetadata(this)
            else UpdateManager.checkNow(this, automatic = intent.getBooleanExtra("debug_update_automatic_stage", false))
        }
        // A slot card or lens tap asked for a tab to be shown: make sure the home tab strip is the screen that receives it.
        // Only THIS intent carrying the card's extra moves the screen; a leftover request or any other intent does not.
        if (requestSlotFromNotification(intent)) screen = Screen.HOME
        // A lens tap asked for a tab to be shown: leave the consent screens alone, open the home tab strip
        // from the other home screens, and drop the request where the strip cannot be shown.
        if (BrowserController.openSlotRequest.value != null) {
            when (screen) {
                Screen.AI_NOTIFICATIONS, Screen.DICTATION_RECORDS, Screen.ACTIVITY_SLOT, Screen.ACTIVITY_SESSION -> screen = Screen.HOME
                Screen.PLAY_DISCLOSURE, Screen.CONSENT -> BrowserController.clearOpenSlotRequest()
                else -> {}
            }
        }
        refreshAll()
    }

    /** The display the window is on (0 = phone screen; a DeX monitor has its own id), or INVALID_DISPLAY when unknown. */
    private fun windowDisplayId(): Int {
        // Activity.getDisplay() is API 30+; the decor view's display is the fallback on older releases.
        val id = if (Build.VERSION.SDK_INT >= 30) display?.displayId else window?.decorView?.display?.displayId
        return id?.takeIf { it >= 0 } ?: Display.INVALID_DISPLAY
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) refreshAll()
    }

    private fun acknowledgeConsent() {
        val prefs = getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_DISCLOSURE_SHOWN, true).apply()
        screen = Screen.HOME
        // A single in-memory attempt follows explicit consent. Losing focus merely suspends its
        // queued callback; leaving this activity cancels it. Never arm on an ordinary app launch.
        firstSetup.accept(prefs.getBoolean(KEY_FIRST_SETUP_OPENED, false))
        scheduleFirstSetup()
    }

    private fun scheduleFirstSetup() {
        if (!firstSetup.ready || !topResumed || !hasWindowFocus() || firstSetupScheduled) return
        firstSetupScheduled = true
        mainHandler.postDelayed(firstSetupRunnable, 600)
    }

    private fun unscheduleFirstSetup() {
        mainHandler.removeCallbacks(firstSetupRunnable)
        firstSetupScheduled = false
    }

    private fun cancelFirstSetup() {
        firstSetup.cancel()
        unscheduleFirstSetup()
    }

    /** Select the first missing gate, returning true only when its platform launch was dispatched. */
    private fun launchFirstMissingPermissionScreen(): Boolean {
        refreshAll()
        return try {
            when {
                !a11yEnabled -> launchAccessibilityDetailsSettings()
                !batteryExempt -> { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))); true }
                !notifGranted -> launchNotificationPermission()
                !installUnknownApps -> { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))); true }
                !overlayGranted -> { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); true }
                else -> false
            }
        } catch (_: Exception) {
            // The Home checklist still has a button for every gate.
            false
        }
    }

    // --- Live state: one ticker refreshes every gate the Home/Settings screens show, so returning
    // from a Settings screen or a background start/stop always reflects reality within TICK_MS.

    private fun startTicking() {
        if (ticking) return
        ticking = true
        val tick = object : Runnable {
            override fun run() {
                refreshAll()
                if (ticking) mainHandler.postDelayed(this, TICK_MS)
            }
        }
        mainHandler.post(tick)
    }

    private fun refreshAll() {
        a11yEnabled = DeviceChecks.isAccessibilityServiceEnabled(this)
        restrictedSettingsAllowed = DeviceChecks.isRestrictedSettingsLifted(this)
        batteryExempt = DeviceChecks.isIgnoringBatteryOptimizations(this)
        notifGranted = DeviceChecks.hasNotificationPermission(this)
        installUnknownApps = DeviceChecks.canInstallUnknownApps(this)
        overlayGranted = Settings.canDrawOverlays(this)
        mcpRunning = McpServer.instance?.running == true
        unpairedActivity = if (mcpRunning) ChatGptOAuth.unpairedActivity() else UnpairedToolPresence.Snapshot()
        deviceBridgeEnabled = DeviceBridge.ownerEnabled(this)
        deviceBridgeState = DeviceBridge.state
        deviceBridgeError = DeviceBridge.lastError
        deviceBridgeId = DeviceBridgeKeys.id(this)
        tokens = ClientSessions.list(this)
        chatGptPairingSeconds = ChatGptOAuth.pairingSecondsLeft()
        if (chatGptPairingSeconds <= 0) chatGptPairingCode = null
        eyeOverlayRunning = EyeOverlayService.isShowing
        skipAdEnabled = YoutubeSkipAd.isEnabled(this)
        skipAdPressCount = YoutubeSkipAd.pressCount(this)
        sessions = ClientSessions.liveSessions().map {
            SessionUi(
                name = it.tokenName,
                clientInfo = it.clientInfo?.toString(),
                toolCallCount = it.toolCallCount,
                lastToolCallAtEpochMs = it.lastToolCallAtEpochMs,
            )
        }
        // statusJson() stores JSONObject.NULL (not a missing key) when these aren't known yet --
        // isNull() is the one check that reads correctly either way; optString(key, null) would
        // instead stringify JSONObject.NULL into the literal text "null".
        val update = UpdateManager.statusJson(this)
        updateLatestVersionName = if (update.isNull("latestVersionName")) null else update.optString("latestVersionName")
        updateLatestVersionCode = if (update.isNull("latestVersionCode")) null else update.optLong("latestVersionCode")
        updateLastError = if (update.isNull("lastError")) null else update.optString("lastError")
        updateInstallPhase = UpdateManager.installPhase
        mcpInstallEnabled = UpdateManager.mcpInstallEnabled(this)
        updateDownloadPercent = UpdateManager.downloadPercent
    }

    // --- Service toggles

    private fun onMcpToggle(checked: Boolean) {
        if (checked) {
            startForegroundService(Intent(this, McpServer::class.java))
        } else {
            startService(Intent(this, McpServer::class.java).setAction(McpServer.ACTION_STOP))
        }
        mcpRunning = checked
    }

    private fun onDeviceBridgeToggle(enabled: Boolean) {
        // Persist only the owner's explicit choice, not a transient WebSocket status.
        DeviceBridge.setOwnerEnabled(this, enabled)
        if (enabled) {
            // Foreground MCP service remains the owner kill switch.
            if (McpServer.instance == null) {
                startForegroundService(Intent(this, McpServer::class.java))
            }
            DeviceBridge.start(this)
        } else {
            DeviceBridge.stop()
        }
        refreshAll()
    }

    private fun copyDeviceBridgeKey() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("appbot-device-key", DeviceBridgeKeys.key(this)))
        Toast.makeText(this, "기기 키가 복사되었습니다. GitHub 비밀값에만 넣으세요.", Toast.LENGTH_LONG).show()
    }

    // --- AppBot Eye floating overlay: same "tap opens the system permission screen until granted"
    // pattern as the accessibility row -- a Switch can't actually request SYSTEM_ALERT_WINDOW
    // itself (no runtime request dialog exists for it), only the Settings screen can grant it.

    private fun onEyeOverlayToggle(checked: Boolean) {
        if (!Settings.canDrawOverlays(this)) {
            cancelFirstSetup()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (checked) {
            startService(Intent(this, EyeOverlayService::class.java))
        } else {
            startService(Intent(this, EyeOverlayService::class.java).setAction(EyeOverlayService.ACTION_STOP))
        }
        eyeOverlayRunning = checked
    }

    // --- One switch for video ad skipping and scoped orientation recovery.

    private fun onSkipAdToggle(checked: Boolean) {
        YoutubeSkipAd.setEnabled(this, checked)
        skipAdEnabled = checked
    }

    // --- Settings screen's "새 버전 설치" (install new version) button.

    private fun onInstallUpdate() {
        cancelFirstSetup()
        UpdateManager.installNow(this)
        refreshAll()
        if (updateInstallPhase == UpdateManager.InstallPhase.AWAITING_PERMISSION) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
    }

    private fun onRecheckUpdate() {
        // Refresh is not consent to install. Keep the same cache-only preparation path.
        UpdateManager.checkNow(this, automatic = true)
        refreshAll()
    }

    private var codeGate = PairingCodeGate(LockPrompt()) { ChatGptOAuth.generatePairingCode() }

    private val codeLock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { answer ->
        codeGate.closed(answer.resultCode == RESULT_OK)?.let {
            chatGptPairingCode = it
            chatGptPairingSeconds = ChatGptOAuth.pairingSecondsLeft()
        }
    }

    @Suppress("DEPRECATION") // the platform prompt for PIN, pattern, password or fingerprint on every API level we support
    private fun askForChatGptCode() {
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        val prompt = if (keyguard.isDeviceSecure) keyguard.createConfirmDeviceCredentialIntent("페어링 코드 만들기", null) else null
        if (prompt == null) Toast.makeText(this, "화면 잠금이 없는 폰에서는 코드를 만들지 않아요. 설정에서 화면 잠금을 켠 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show()
        else if (codeGate.tap()) codeLock.launch(prompt)
    }

    private fun copyChatGptCode() {
        val code = chatGptPairingCode ?: return
        // a tap made by a tool is not the owner's
        if (!WindowCapture.activity.ownerMayEnable()) {
            Toast.makeText(this, "AI가 조작 중이라 복사하지 않았어요. 10초 뒤에 다시 눌러 주세요", Toast.LENGTH_SHORT).show()
            return
        }
        PairingClip.copy(this, code, chatGptPairingSeconds)
        Toast.makeText(this, "페어링 코드가 복사되었습니다", Toast.LENGTH_SHORT).show()
    }

    private fun revokeChatGpt() {
        ChatGptOAuth.revokeAll(this)
        PairingClip.clear(this)
        chatGptPairingCode = null
        chatGptPairingSeconds = 0
        Toast.makeText(this, "ChatGPT OAuth 연결이 폐기되었습니다", Toast.LENGTH_SHORT).show()
    }

    // --- Per-AI named tokens (step 7: identity)

    private fun copyToken(entry: TokenUi) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("appbot-token-${entry.name}", entry.secret ?: return))
        Toast.makeText(this, R.string.home_token_copied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun addToken(name: String) {
        ClientSessions.add(this, name)
        refreshAll()
    }

    private fun rotateToken(entry: TokenUi) {
        ClientSessions.rotate(this, entry.id)
        refreshAll()
    }

    private fun revokeToken(entry: TokenUi) {
        ClientSessions.revoke(this, entry.id)
        refreshAll()
    }

    private fun revokeOwnerWrite(entry: TokenUi) {
        OwnerWrite.consent(this).revoke(entry.id)
        refreshAll()
    }

    // --- Setup checklist: five gates Android puts between a sideloaded accessibility app and
    // actually working. The checks themselves live in DeviceChecks, shared with McpServer's
    // /health route, so the checklist and /health never disagree about the same gate.

    // Shared with the Home screen's own dedicated AccessibilityWizardCard (checklist item 1's
    // button does the same thing).
    private fun openAppInfoSettings() {
        cancelFirstSetup()
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    // --- Accessibility wizard (owner's own real-device report, 2026-11-29): Android has no API
    // for an app to turn its own accessibility service on, so this is the next best thing -- a
    // 3-step guided card instead of one bare switch. 3 steps because of a real-device quirk
    // already documented on the checklist: the App Info ⋮ menu's "allow restricted settings"
    // item sometimes only appears after Accessibility settings has been opened once, so step 1
    // opens it first (not expected to work yet), step 2 lifts the restriction, step 3 re-opens it
    // to actually flip the toggle.


    // "android.settings.ACCESSIBILITY_DETAILS_SETTINGS" (API 26+, AOSP's own
    // AccessibilityDetailsSettingsFragment) lands directly on AppBot's own toggle instead of the
    // generic installed-services list -- it's a @hide action with no symbolic Settings.ACTION_*
    // constant in the public SDK, so it's built from the literal string; Intent.EXTRA_COMPONENT_NAME
    // (public since API 26) is the extra it reads. Older API levels, an OEM that doesn't support
    // the details intent, or any other resolution failure fall back to the generic list.
    /** Play build only: true until the owner has agreed on the prominent disclosure (the screen that must come before any accessibility settings intent). */
    private fun playDisclosurePending(): Boolean =
        Distribution.PLAY && !getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PLAY_DISCLOSURE_ACCEPTED, false)

    private fun openAccessibilityDetailsSettings() {
        cancelFirstSetup()
        launchAccessibilityDetailsSettings()
    }

    private fun launchAccessibilityDetailsSettings(): Boolean {
        if (playDisclosurePending()) { screen = Screen.PLAY_DISCLOSURE; return false } // never open the settings intent before the disclosure was agreed
        val key = ComponentName(this, AppBotA11yService::class.java).flattenToString()
        // Owner 2026-12-17: the settings button must land on AppBot's own row. Rung 1 is the
        // details screen with the toggle; rung 2 is the list with AppBot's row highlighted
        // (:settings:fragment_args_key, honoured by AOSP and Samsung Settings); rung 3 the plain list.
        val highlight = Bundle().apply { putString(":settings:fragment_args_key", key) }
        val rungs = listOf(
            Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, key),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", key)
                .putExtra(":settings:show_fragment_args", highlight),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
        )
        for ((index, intent) in rungs.withIndex()) {
            try {
                startActivity(intent)
                // which rung opened (1 = AppBot's own details page, 2 = the list with AppBot highlighted, 3 = the plain list): one line, no personal data
                android.util.Log.i("AppBot", "accessibility settings opened via rung ${index + 1} of ${rungs.size}")
                return true
            } catch (_: Exception) {
                // try the next rung
            }
        }
        return false
    }

    private fun buildChecklistRows(): List<ChecklistRowUi> = listOf(
        ChecklistRowUi(
            label = getString(R.string.checklist_item1_label),
            hint = getString(R.string.checklist_item1_hint),
            buttonLabel = getString(R.string.checklist_item1_button),
            done = a11yEnabled,
            testTag = "checklist_button_1",
        ) { openAppInfoSettings() },
        ChecklistRowUi(
            label = getString(R.string.checklist_item2_label),
            hint = getString(R.string.checklist_item2_hint),
            buttonLabel = getString(R.string.checklist_item2_button),
            done = a11yEnabled,
            testTag = "checklist_button_2",
        ) { openAccessibilityDetailsSettings() },
        ChecklistRowUi(
            label = getString(R.string.checklist_item3_label),
            hint = getString(R.string.checklist_item3_hint),
            buttonLabel = getString(R.string.checklist_item3_button),
            done = batteryExempt,
            testTag = "checklist_button_3",
        ) { cancelFirstSetup(); startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) },
        ChecklistRowUi(
            label = getString(R.string.checklist_item4_label),
            hint = getString(R.string.checklist_item4_hint),
            buttonLabel = getString(R.string.checklist_item4_button),
            done = notifGranted,
            testTag = "checklist_button_4",
        ) { requestNotificationPermission() },
        ChecklistRowUi(
            label = getString(R.string.checklist_item5_label),
            hint = getString(R.string.checklist_item5_hint),
            buttonLabel = getString(R.string.checklist_item5_button),
            done = installUnknownApps,
            testTag = "checklist_button_5",
        ) { cancelFirstSetup(); startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) },
        ChecklistRowUi(
            label = getString(R.string.checklist_item6_label),
            hint = getString(R.string.checklist_item6_hint),
            buttonLabel = getString(R.string.checklist_item6_button),
            done = overlayGranted,
            testTag = "checklist_button_6",
        ) { cancelFirstSetup(); startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) },
    )

    /** Names of the AIs with a live session this run: the client's own name from initialize, else the token's label. */
    private fun connectedAiNames(): List<String> =
        ClientSessions.liveSessions().map { it.clientInfo?.optString("name").orEmpty().ifEmpty { it.tokenName } }.distinct()

    private fun requestNotificationPermission() {
        cancelFirstSetup()
        launchNotificationPermission()
    }

    private fun launchNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val prefs = getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        val askedBefore = prefs.getBoolean(KEY_NOTIF_REQUESTED, false)
        val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(this, android.Manifest.permission.POST_NOTIFICATIONS)
        if (!askedBefore || canAskAgain) {
            prefs.edit().putBoolean(KEY_NOTIF_REQUESTED, true).apply()
            ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        } else {
            // Asked before and the system won't show its own dialog again ("don't ask again" was
            // chosen): the only way left is the app's own notification settings screen.
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        return true
    }

    // --- Debug-only CI hooks: see UpdateManager.setDebugBaseUrlOverride's own doc comment for why
    // these are safe on a release build (DeviceChecks.isDebugBuild reads AGP's own manifest flag).

    private fun applyDebugIntentOverrides(intent: Intent?, firstCreation: Boolean = true) {
        intent?.getStringExtra("debug_update_base_url")?.let { UpdateManager.setDebugBaseUrlOverride(this, it) }
        if (firstCreation && DeviceChecks.isDebugBuild(this) && intent?.getBooleanExtra("debug_force_consent", false) == true) {
            screen = Screen.CONSENT
        }
        // CI scripts that test other features (core hot-swap, DeX window, screenshots) must not be pulled into Settings
        // by the first-launch permission screen; android-appbot-mcp-check.sh is the one script that proves that screen.
        if (DeviceChecks.isDebugBuild(this) && intent?.getBooleanExtra("debug_skip_first_setup", false) == true) {
            getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_FIRST_SETUP_OPENED, true).apply()
        }
        if (intent?.hasExtra("debug_skip_ad_fixture_mode") == true) {
            YoutubeSkipAd.setDebugFixtureMode(this, intent.getBooleanExtra("debug_skip_ad_fixture_mode", false))
        }
    }

    /** A browser slot card opened AppBot: HomeSdkTabs shows that slot's tab when Home mounts. */
    private fun requestSlotFromNotification(intent: Intent?): Boolean {
        val slot = intent?.getIntExtra(BrowserSlotNotifications.EXTRA_SLOT, 0) ?: 0
        val epoch = intent?.getStringExtra(BrowserSlotNotifications.EXTRA_EPOCH)
        intent?.removeExtra(BrowserSlotNotifications.EXTRA_SLOT)
        intent?.removeExtra(BrowserSlotNotifications.EXTRA_EPOCH)
        if (screen == Screen.CONSENT || screen == Screen.PLAY_DISCLOSURE) return false
        if (!BrowserSlotNotifications.isCurrent(slot, epoch)) return false
        BrowserController.requestOpenSlot(slot, epoch)
        return true
    }

    private fun scheduleUpdateChecks() {
        if (Distribution.PLAY) return
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this)
            .enqueueUniquePeriodicWork("appbot-update-check", ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Same shape as [scheduleUpdateChecks], for the signed core (CoreHost) instead of the APK itself. */
    private fun scheduleCoreUpdateChecks() {
        if (Distribution.PLAY) return
        val request = PeriodicWorkRequestBuilder<CoreUpdateCheckWorker>(6, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this)
            .enqueueUniquePeriodicWork("appbot-core-update-check", ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Signed dictation-engine data (Rank15 bank + policy): data only, no APK reinstall. */
    private fun scheduleDictationEngineUpdateChecks() {
        if (Distribution.PLAY) return
        val request = PeriodicWorkRequestBuilder<DictationEngineOtaWorker>(12, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this)
            .enqueueUniquePeriodicWork("appbot-dictation-engine-update-check", ExistingPeriodicWorkPolicy.KEEP, request)
    }
}
