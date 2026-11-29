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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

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
    }

    private lateinit var checklistContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var tunnelSwitch: Switch
    private lateinit var tunnelStatusText: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollingTunnel = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = getOrCreateToken(this)
        maybeShowDisclosure()
        applyDebugUpdateOverride(intent)
        scheduleUpdateChecks()
        UpdateManager.checkNow(this)

        val info = TextView(this).apply {
            text = "MCP endpoint: http://127.0.0.1:${McpServer.PORT}/mcp\n" +
                "Authorization: Bearer $token\n\n" +
                "Tools: ${McpServer.TOOLS.joinToString(", ")}"
            setPadding(48, 48, 48, 48)
        }
        checklistContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 0, 48, 24)
        }
        statusText = TextView(this).apply {
            text = getString(R.string.status_placeholder)
            setPadding(48, 4, 48, 4)
            setTextIsSelectable(true)
        }
        val start = Button(this).apply {
            text = "Start MCP server"
            setOnClickListener { startForegroundService(Intent(this@MainActivity, McpServer::class.java)) }
        }
        val stop = Button(this).apply {
            text = "Stop MCP server"
            setOnClickListener {
                startService(Intent(this@MainActivity, McpServer::class.java).setAction(McpServer.ACTION_STOP))
            }
        }
        val checkStatus = Button(this).apply {
            text = getString(R.string.status_check_button)
            setOnClickListener { statusText.text = McpServer.buildHealthJson(this@MainActivity).toString(2) }
        }
        val copyStatus = Button(this).apply {
            text = getString(R.string.status_copy_button)
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("appbot-status", statusText.text))
                Toast.makeText(this@MainActivity, R.string.status_copied_toast, Toast.LENGTH_SHORT).show()
            }
        }
        tunnelStatusText = TextView(this).apply {
            setPadding(48, 4, 48, 4)
            setTextIsSelectable(true)
        }
        tunnelSwitch = Switch(this).apply {
            text = getString(R.string.tunnel_switch_label)
            // Opt-in, never persisted: a fresh process always finds TunnelManager at IDLE, so
            // this naturally starts off. Read (not hardcode) the real state here so recreating
            // the Activity within the SAME process (e.g. rotation) can't show "off" while a
            // tunnel the user actually started is still running.
            isChecked = TunnelManager.state.let { it == TunnelManager.State.STARTING || it == TunnelManager.State.RUNNING }
            setOnCheckedChangeListener { _, checked ->
                // refreshTunnelStatus() below also sets isChecked, which can re-fire this listener;
                // both branches are guarded by TunnelManager's own state so that a poll-driven
                // false (reached after a real failure) never calls stop() and wipes the error it
                // just surfaced -- only an actually-active tunnel gets torn down here.
                if (checked) {
                    startTunnel()
                } else if (TunnelManager.state == TunnelManager.State.STARTING || TunnelManager.state == TunnelManager.State.RUNNING) {
                    TunnelManager.stop()
                    refreshTunnelStatus()
                }
            }
        }
        // ScrollView: the checklist can run longer than the screen. Start/Stop stay right after
        // the token info, near the top, so they stay reachable without scrolling either way.
        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(info)
                addView(start)
                addView(stop)
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.status_title)
                    setPadding(48, 24, 48, 0)
                    textSize = 18f
                })
                addView(checkStatus)
                addView(copyStatus)
                addView(statusText)
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.tunnel_title)
                    setPadding(48, 24, 48, 0)
                    textSize = 18f
                })
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.tunnel_hint)
                    setPadding(48, 4, 48, 4)
                })
                addView(tunnelSwitch)
                addView(tunnelStatusText)
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.checklist_title)
                    setPadding(48, 24, 48, 0)
                    textSize = 18f
                })
                addView(checklistContainer)
            })
        })
        refreshChecklist()
        refreshTunnelStatus()
    }

    override fun onResume() {
        super.onResume()
        // The owner leaves the app to visit a Settings screen and comes back: re-check every gate.
        refreshChecklist()
        refreshTunnelStatus()
        if (TunnelManager.state == TunnelManager.State.STARTING) pollTunnelWhileStarting()
    }

    // singleTask routes a later launch here instead of a fresh onCreate; CI's debug-only override
    // (see applyDebugUpdateOverride) needs both paths to actually reach the running Activity.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyDebugUpdateOverride(intent)
        UpdateManager.checkNow(this)
    }

    override fun onPause() {
        super.onPause()
        pollingTunnel = false // stop polling the UI; TunnelManager itself keeps running regardless
        mainHandler.removeCallbacksAndMessages(null)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) refreshChecklist()
    }

    /** First-run disclosure, non-dismissable without acknowledgement, shown before any other interaction. */
    private fun maybeShowDisclosure() {
        val prefs = getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DISCLOSURE_SHOWN, false)) return
        AlertDialog.Builder(this)
            .setTitle(R.string.disclosure_title)
            .setMessage(R.string.disclosure_body)
            .setCancelable(false)
            .setPositiveButton(R.string.disclosure_ok) { d, _ ->
                prefs.edit().putBoolean(KEY_DISCLOSURE_SHOWN, true).apply()
                d.dismiss()
            }
            .show()
    }

    // --- Setup checklist: four gates Android puts between a sideloaded accessibility app and
    // actually working. Each row re-checks on every onResume (the owner returns from Settings).
    // The checks themselves live in DeviceChecks, shared with McpServer's /health route, so the
    // checklist and /health never disagree about the same gate.

    private data class ChecklistRow(val label: Int, val hint: Int, val button: Int, val done: Boolean, val action: () -> Unit)

    private fun refreshChecklist() {
        val a11yDone = DeviceChecks.isAccessibilityServiceEnabled(this)
        val rows = listOf(
            // Android itself gives no direct API to read "restricted settings" state; a11y
            // becoming enabled is proof it was already lifted, so this row mirrors that result
            // rather than claiming a check it cannot truthfully make on its own.
            ChecklistRow(R.string.checklist_item1_label, R.string.checklist_item1_hint, R.string.checklist_item1_button, a11yDone) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            },
            ChecklistRow(R.string.checklist_item2_label, R.string.checklist_item2_hint, R.string.checklist_item2_button, a11yDone) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            ChecklistRow(R.string.checklist_item3_label, R.string.checklist_item3_hint, R.string.checklist_item3_button, DeviceChecks.isIgnoringBatteryOptimizations(this)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            },
            ChecklistRow(R.string.checklist_item4_label, R.string.checklist_item4_hint, R.string.checklist_item4_button, DeviceChecks.hasNotificationPermission(this)) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@ChecklistRow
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
            },
            ChecklistRow(R.string.checklist_item5_label, R.string.checklist_item5_hint, R.string.checklist_item5_button, DeviceChecks.canInstallUnknownApps(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            },
        )
        checklistContainer.removeAllViews()
        for (row in rows) {
            checklistContainer.addView(TextView(this).apply {
                text = getString(row.label) + "  [" +
                    getString(if (row.done) R.string.checklist_status_done else R.string.checklist_status_pending) + "]"
                setPadding(0, 24, 0, 0)
            })
            checklistContainer.addView(TextView(this).apply {
                text = getString(row.hint)
                setPadding(0, 4, 0, 4)
            })
            if (!row.done) {
                checklistContainer.addView(Button(this).apply {
                    text = getString(row.button)
                    setOnClickListener { row.action() }
                })
            }
        }
    }

    // --- Remote connection (Cloudflare quick tunnel): opt-in, off by default, off again on every
    // app restart (TunnelManager holds no persisted state), stopped by the Stop MCP server kill
    // switch. Every request through it still needs the bearer token; see McpServer/TunnelManager.

    private fun startTunnel() {
        TunnelManager.start(this)
        refreshTunnelStatus()
        pollTunnelWhileStarting()
    }

    /** TunnelManager.start() runs on a background thread; poll the UI until it settles. */
    private fun pollTunnelWhileStarting() {
        if (pollingTunnel) return
        pollingTunnel = true
        val poll = object : Runnable {
            override fun run() {
                refreshTunnelStatus()
                if (TunnelManager.state == TunnelManager.State.STARTING) {
                    mainHandler.postDelayed(this, 500)
                } else {
                    pollingTunnel = false
                }
            }
        }
        mainHandler.post(poll)
    }

    private fun refreshTunnelStatus() {
        tunnelSwitch.isChecked = TunnelManager.state.let { it == TunnelManager.State.STARTING || it == TunnelManager.State.RUNNING }
        val stateLabel = getString(
            when (TunnelManager.state) {
                TunnelManager.State.IDLE -> R.string.tunnel_state_idle
                TunnelManager.State.STARTING -> R.string.tunnel_state_starting
                TunnelManager.State.RUNNING -> R.string.tunnel_state_running
                TunnelManager.State.ERROR -> R.string.tunnel_state_error
            }
        )
        tunnelStatusText.text = buildString {
            append(stateLabel)
            TunnelManager.url?.let { append("\n").append(it) }
            TunnelManager.error?.let { append("\n").append(it) }
        }
    }

    // --- Auto-update: /health and this screen's "상태 점검" JSON (via buildHealthJson, which
    // already includes UpdateManager.statusJson) show installed/latest version, last check time,
    // and any error. No separate UI section needed beyond the checklist row above.

    /** CI-only, debug builds only: see UpdateManager.setDebugBaseUrlOverride's own doc comment. */
    private fun applyDebugUpdateOverride(intent: Intent?) {
        intent?.getStringExtra("debug_update_base_url")?.let { UpdateManager.setDebugBaseUrlOverride(this, it) }
    }

    private fun scheduleUpdateChecks() {
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this)
            .enqueueUniquePeriodicWork("appbot-update-check", ExistingPeriodicWorkPolicy.KEEP, request)
    }
}
