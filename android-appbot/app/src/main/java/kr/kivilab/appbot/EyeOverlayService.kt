package kr.kivilab.appbot

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * AppBot Eye: a floating overlay (SYSTEM_ALERT_WINDOW) showing which AI session is connected and
 * its most recent tool call, with a tap-to-stop control that stops McpServer -- disconnecting
 * every AI at once, the same kill switch as the MCP notification's own Stop action. Needs the
 * "draw over other apps" permission (Settings.canDrawOverlays); MainActivity's Home screen is the
 * only place that starts or stops this service, after confirming that permission is granted.
 *
 * Two separate overlay windows, not one: a window's touchable region is all-or-nothing for its
 * whole rectangle, so a single window covering both the status line and the stop button would
 * swallow every tap anywhere on it -- including over the status text, which has nothing to click
 * (real bug, caught via PR 667's own CI: it was silently eating the owner's taps on whatever sits
 * underneath, the Home screen's own Settings button among them). The status window carries
 * FLAG_NOT_TOUCHABLE so every tap on it passes straight through to the app below; only the small,
 * separate stop-button window is actually touchable, sized and positioned to cover just itself.
 *
 * Plain Android views, not Compose: this window lives outside any Activity's Compose tree, and
 * uiautomator reads a plain View's contentDescription directly, which is what CI's proof taps by.
 */
class EyeOverlayService : Service() {

    companion object {
        const val ACTION_STOP = "kr.kivilab.appbot.EYE_STOP"
        const val DESC_STATUS = "eye_overlay_status"
        const val DESC_STOP_BUTTON = "eye_overlay_stop_button"
        private const val TICK_MS = 1000L
        private const val MARGIN_X = 16
        private const val MARGIN_Y = 64

        @Volatile
        var isShowing: Boolean = false
            private set

        /** Set only if [addOverlay] itself threw -- never cleared by a later successful start,
         * so CI (and the owner) can see the real cause of a one-off failure after the fact. */
        @Volatile
        var lastError: String? = null
            private set
    }

    private var windowManager: WindowManager? = null
    private var statusText: TextView? = null
    private var stopButton: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var ticking = false

    override fun onCreate() {
        super.onCreate()
        try {
            addOverlay()
            isShowing = true
            startTicking()
        } catch (e: Exception) {
            // Real failure, PR 667's own first CI run: the overlay never appeared and the
            // service's own crash/cause was invisible from outside it (MainActivity's toggle sets
            // its optimistic "running" state before any confirmation comes back, since
            // WindowManager.addView gives none). Record it instead of silently stopping, so a
            // repeat is diagnosable from /health rather than guessed at again.
            lastError = e.toString()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        ticking = false
        handler.removeCallbacksAndMessages(null)
        removeOverlay()
        isShowing = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun addOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val type = overlayType()

        val statusParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            // Never focusable (must not steal keyboard focus or back-press from the foreground
            // app), and never touchable -- this window only ever displays text, nothing to tap,
            // and must never block a real tap meant for whatever is underneath it.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = MARGIN_X
            y = MARGIN_Y
        }

        val status = TextView(this).apply {
            contentDescription = DESC_STATUS
            setTextColor(Color.WHITE)
            textSize = 11f
            setBackgroundColor(Color.argb(200, 20, 20, 20))
            setPadding(20, 16, 20, 16)
            text = getString(R.string.eye_overlay_idle)
        }
        statusText = status
        wm.addView(status, statusParams)

        // Added only once the status line's own height is known (the next layout pass), so the
        // button sits directly beneath it with no gap or overlap -- the two windows don't share a
        // parent layout to stack automatically the way the original single-window version did.
        status.post {
            if (statusText == null) return@post // removeOverlay() already ran
            val stopParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = MARGIN_X
                y = MARGIN_Y + status.height
            }
            val stop = TextView(this).apply {
                contentDescription = DESC_STOP_BUTTON
                setTextColor(Color.WHITE)
                textSize = 11f
                setBackgroundColor(Color.argb(200, 20, 20, 20))
                setPadding(20, 8, 20, 16)
                text = getString(R.string.eye_overlay_stop)
                isClickable = true
                setOnClickListener {
                    startService(Intent(this@EyeOverlayService, McpServer::class.java).setAction(McpServer.ACTION_STOP))
                }
            }
            stopButton = stop
            try {
                windowManager?.addView(stop, stopParams)
            } catch (_: Exception) {
                // Service may already be stopping; nothing left to add a window to.
            }
        }
    }

    private fun removeOverlay() {
        try { statusText?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        try { stopButton?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        statusText = null
        stopButton = null
        windowManager = null
    }

    private fun startTicking() {
        if (ticking) return
        ticking = true
        val tick = object : Runnable {
            override fun run() {
                refresh()
                if (ticking) handler.postDelayed(this, TICK_MS)
            }
        }
        handler.post(tick)
    }

    private fun refresh() {
        val sessions = ClientSessions.liveSessions()
        val mostRecent = sessions.maxByOrNull { it.lastToolCallAtEpochMs ?: it.startedAtEpochMs }
        statusText?.text = if (mostRecent == null) {
            getString(R.string.eye_overlay_idle)
        } else {
            val doing = if (mostRecent.toolCallCount > 0) {
                getString(R.string.eye_overlay_doing_tool, mostRecent.toolCallCount)
            } else {
                getString(R.string.eye_overlay_doing_connected)
            }
            getString(R.string.eye_overlay_connected, mostRecent.tokenName, doing)
        }
    }
}
