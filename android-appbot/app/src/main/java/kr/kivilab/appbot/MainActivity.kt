package kr.kivilab.appbot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
import androidx.core.app.ActivityCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kr.kivilab.appbot.ui.ChecklistRowUi
import kr.kivilab.appbot.ui.ConsentScreen
import kr.kivilab.appbot.ui.HomeScreen
import kr.kivilab.appbot.ui.theme.AppBotTheme
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    companion object {
        /** Per-install bearer token, generated once and shown to the owner. */
        fun getOrCreateToken(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
            prefs.getString(McpServer.KEY_TOKEN, null)?.let { return it }
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val token = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString(McpServer.KEY_TOKEN, token).apply()
            return token
        }

        private const val KEY_DISCLOSURE_SHOWN = "disclosure_shown"
        private const val KEY_NOTIF_REQUESTED = "notif_permission_requested"
        private const val REQ_NOTIFICATIONS = 1001
        private const val TICK_MS = 500L
    }

    private lateinit var token: String
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ticking = false

    // --- Compose state: a plain field `by mutableStateOf(...)` works outside @Composable code
    // too (property-delegate operators from androidx.compose.runtime), so the rest of this class
    // stays as direct and readable as the View-based version it replaces -- just writing these
    // fields is what drives recomposition, no separate ViewModel needed for an app this small.
    private var showConsent by mutableStateOf(false)
    private var a11yEnabled by mutableStateOf(false)
    private var batteryExempt by mutableStateOf(false)
    private var notifGranted by mutableStateOf(false)
    private var installUnknownApps by mutableStateOf(false)
    private var mcpRunning by mutableStateOf(false)
    private var tunnelState by mutableStateOf(TunnelManager.State.IDLE)
    private var tunnelUrl by mutableStateOf<String?>(null)
    private var tunnelError by mutableStateOf<String?>(null)
    private var statusJsonText by mutableStateOf("")
    private var updateLatestVersionName by mutableStateOf<String?>(null)
    private var updateLastError by mutableStateOf<String?>(null)

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = getOrCreateToken(this)
        statusJsonText = getString(R.string.status_placeholder)
        showConsent = !getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DISCLOSURE_SHOWN, false)
        applyDebugIntentOverrides(intent)
        scheduleUpdateChecks()
        UpdateManager.checkNow(this)
        refreshAll()

        setContent {
            AppBotTheme {
                Surface(modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                    if (showConsent) {
                        ConsentScreen(
                            tunnelOn = tunnelState == TunnelManager.State.STARTING || tunnelState == TunnelManager.State.RUNNING,
                            onTunnelToggle = ::onTunnelToggle,
                            onContinue = ::acknowledgeConsent,
                        )
                    } else {
                        HomeScreen(
                            a11yEnabled = a11yEnabled,
                            onA11yRowClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                            mcpRunning = mcpRunning,
                            onMcpToggle = ::onMcpToggle,
                            tunnelState = tunnelState,
                            tunnelUrl = tunnelUrl,
                            tunnelErrorText = tunnelError,
                            onTunnelToggle = ::onTunnelToggle,
                            endpoint = "http://127.0.0.1:${McpServer.PORT}/mcp",
                            token = token,
                            onCopyToken = ::copyToken,
                            checklistRows = buildChecklistRows(),
                            statusJsonText = statusJsonText,
                            onCheckStatus = { statusJsonText = McpServer.buildHealthJson(this@MainActivity).toString(2) },
                            onCopyStatus = ::copyStatus,
                            versionName = DeviceChecks.appVersionName(this@MainActivity),
                            updateLatestVersionName = updateLatestVersionName,
                            updateLastError = updateLastError,
                            onReviewConsent = { showConsent = true },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
        startTicking()
    }

    override fun onPause() {
        super.onPause()
        ticking = false
        mainHandler.removeCallbacksAndMessages(null)
    }

    // singleTask routes a later launch here instead of a fresh onCreate; CI's debug-only overrides
    // (see applyDebugIntentOverrides) need both paths to actually reach the running Activity.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyDebugIntentOverrides(intent)
        UpdateManager.checkNow(this)
        refreshAll()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) refreshAll()
    }

    private fun acknowledgeConsent() {
        getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DISCLOSURE_SHOWN, true).apply()
        showConsent = false
    }

    // --- Live state: one ticker refreshes every gate the Home/Consent screens show, so returning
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
        batteryExempt = DeviceChecks.isIgnoringBatteryOptimizations(this)
        notifGranted = DeviceChecks.hasNotificationPermission(this)
        installUnknownApps = DeviceChecks.canInstallUnknownApps(this)
        mcpRunning = McpServer.instance?.running == true
        tunnelState = TunnelManager.state
        tunnelUrl = TunnelManager.url
        tunnelError = TunnelManager.error
        // statusJson() stores JSONObject.NULL (not a missing key) when these aren't known yet --
        // isNull() is the one check that reads correctly either way; optString(key, null) would
        // instead stringify JSONObject.NULL into the literal text "null".
        val update = UpdateManager.statusJson(this)
        updateLatestVersionName = if (update.isNull("latestVersionName")) null else update.optString("latestVersionName")
        updateLastError = if (update.isNull("lastError")) null else update.optString("lastError")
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

    private fun onTunnelToggle(checked: Boolean) {
        if (checked) {
            TunnelManager.start(this)
        } else if (tunnelState == TunnelManager.State.STARTING || tunnelState == TunnelManager.State.RUNNING) {
            TunnelManager.stop()
        }
        refreshAll()
    }

    private fun copyToken() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("appbot-token", token))
        Toast.makeText(this, R.string.home_token_copied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun copyStatus() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("appbot-status", statusJsonText))
        Toast.makeText(this, R.string.status_copied_toast, Toast.LENGTH_SHORT).show()
    }

    // --- Setup checklist: five gates Android puts between a sideloaded accessibility app and
    // actually working. The checks themselves live in DeviceChecks, shared with McpServer's
    // /health route, so the checklist and /health never disagree about the same gate.

    private fun buildChecklistRows(): List<ChecklistRowUi> = listOf(
        ChecklistRowUi(
            label = getString(R.string.checklist_item1_label),
            hint = getString(R.string.checklist_item1_hint),
            buttonLabel = getString(R.string.checklist_item1_button),
            done = a11yEnabled,
            testTag = "checklist_button_1",
        ) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) },
        ChecklistRowUi(
            label = getString(R.string.checklist_item2_label),
            hint = getString(R.string.checklist_item2_hint),
            buttonLabel = getString(R.string.checklist_item2_button),
            done = a11yEnabled,
            testTag = "checklist_button_2",
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
        ChecklistRowUi(
            label = getString(R.string.checklist_item3_label),
            hint = getString(R.string.checklist_item3_hint),
            buttonLabel = getString(R.string.checklist_item3_button),
            done = batteryExempt,
            testTag = "checklist_button_3",
        ) { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) },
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
        ) { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) },
    )

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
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
    }

    // --- Debug-only CI hooks: see UpdateManager.setDebugBaseUrlOverride's own doc comment for why
    // these are safe on a release build (DeviceChecks.isDebugBuild reads AGP's own manifest flag).

    private fun applyDebugIntentOverrides(intent: Intent?) {
        intent?.getStringExtra("debug_update_base_url")?.let { UpdateManager.setDebugBaseUrlOverride(this, it) }
        if (DeviceChecks.isDebugBuild(this) && intent?.getBooleanExtra("debug_force_consent", false) == true) {
            showConsent = true
        }
    }

    private fun scheduleUpdateChecks() {
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this)
            .enqueueUniquePeriodicWork("appbot-update-check", ExistingPeriodicWorkPolicy.KEEP, request)
    }
}
