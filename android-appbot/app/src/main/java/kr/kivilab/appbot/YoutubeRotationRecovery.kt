package kr.kivilab.appbot

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.OrientationEventListener
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Optional local accessibility feature. Does not change system rotation, skip ads, or use gestures. */
internal class YoutubeRotationRecovery(private val service: AppBotA11yService) {
    companion object {
        private const val PREF = "youtube_ad_rotation_recovery"
        private const val PKG = YoutubeSkipAd.YOUTUBE_PACKAGE
        private const val INTERVAL = 650L
        private fun prefs(ctx: Context) = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        fun isEnabled(ctx: Context) = prefs(ctx).getBoolean(PREF, false)
        fun setEnabled(ctx: Context, enabled: Boolean) {
            prefs(ctx).edit().putBoolean(PREF, enabled).apply()
            AppBotA11yService.instance?.updateYoutubeRotationRecovery()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val manager = service.getSystemService(DisplayManager::class.java)
    private val policy = YoutubeRotationPolicy()
    private var enabled = false
    private var pose: Int? = null
    private var poseAt = 0L
    private var sampleQueued = false
    private val sample = Runnable { sampleQueued = false; inspect() }

    private val orientation = object : OrientationEventListener(service) {
        override fun onOrientationChanged(degrees: Int) {
            val next = if (degrees == ORIENTATION_UNKNOWN) null else {
                val quadrant = ((degrees + 45) / 90) % 4
                val distance = kotlin.math.abs(((degrees - quadrant * 90 + 540) % 360) - 180)
                quadrant.takeIf { distance <= 23 }
            }
            if (pose != next) {
                pose = next
                poseAt = SystemClock.uptimeMillis()
                policy.reset()
            }
        }
    }
    private val displayChanges = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) enqueue()
        }
    }

    fun configure() {
        val want = isEnabled(service) && orientation.canDetectOrientation()
        if (want == enabled) return
        if (!want) { stop(); return }
        enabled = true
        orientation.enable()
        manager?.registerDisplayListener(displayChanges, handler)
        enqueue()
    }

    fun stop() {
        if (!enabled) return
        enabled = false
        orientation.disable()
        manager?.unregisterDisplayListener(displayChanges)
        handler.removeCallbacks(sample)
        sampleQueued = false
        pose = null
        policy.reset()
    }

    fun onEvent(event: AccessibilityEvent?) {
        if (!enabled || event == null) return
        val fromYoutube = event.packageName?.toString() == PKG
        if (fromYoutube && (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                            event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START)) {
            policy.userAction(SystemClock.uptimeMillis())
        }
        if (fromYoutube || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) enqueue()
    }

    private fun enqueue() {
        if (!enabled || sampleQueued) return
        sampleQueued = true
        handler.postDelayed(sample, INTERVAL)
    }

    private data class Controls(
        var ad: Boolean = false,
        val enter: MutableList<AccessibilityNodeInfo> = mutableListOf(),
        val exit: MutableList<AccessibilityNodeInfo> = mutableListOf()
    )

    private fun inspectControls(root: AccessibilityNodeInfo): Controls? {
        val out = Controls()
        var remaining = 350
        fun scan(node: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (node == null || depth > 30 || --remaining < 0) return false
            if (node.packageName?.toString() == PKG && node.isVisibleToUser) {
                val view = node.viewIdResourceName.orEmpty()
                val normalized = view.substringAfter(":id/", "").lowercase()
                val ownId = view.startsWith("$PKG:id/")
                val labels = listOfNotNull(node.contentDescription?.toString(), node.text?.toString())
                    .map { it.trim().lowercase() }
                if ((ownId && normalized in setOf("skip_ad_button", "skip_ads_button", "ad_badge", "ad_progress",
                        "player_ad_progress", "ad_countdown_text")) ||
                    labels.any { it in setOf("skip ad", "skip ads", "광고 건너뛰기") }) out.ad = true
                when (direction(node)) {
                    true -> out.enter.add(node)
                    false -> out.exit.add(node)
                    null -> Unit
                }
            }
            for (i in 0 until node.childCount) if (!scan(node.getChild(i), depth + 1)) return false
            return true
        }
        return out.takeIf { scan(root, 0) }
    }

    /** true enters full screen, false exits it, null is not an unambiguous YouTube control. */
    private fun direction(node: AccessibilityNodeInfo): Boolean? {
        if (node.packageName?.toString() != PKG || !node.isVisibleToUser || !node.isEnabled || !node.isClickable ||
            node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK }) return null
        val id = node.viewIdResourceName ?: return null
        if (id != "$PKG:id/fullscreen_button" && id != "$PKG:id/full_screen_button") return null
        val labels = listOfNotNull(node.contentDescription?.toString(), node.text?.toString()).map { it.trim().lowercase() }
        val enter = labels.any { it == "full screen" || it == "fullscreen" || it == "전체 화면" }
        val exit = labels.any { it == "exit full screen" || it == "exit fullscreen" || it == "전체 화면 종료" || it == "전체 화면 닫기" }
        return if (enter != exit) enter else null
    }

    @Suppress("DEPRECATION")
    private fun inspect() {
        if (!enabled) return
        val root = service.rootInActiveWindow
        val window = root?.window
        val display = manager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (root == null || root.packageName?.toString() != PKG || window == null || display == null ||
            display.state != Display.STATE_ON || window.isInPictureInPictureMode ||
            (Build.VERSION.SDK_INT >= 30 && window.displayId != Display.DEFAULT_DISPLAY)) {
            policy.reset()
            return
        }
        val size = Point().also { display.getRealSize(it) }
        val bounds = Rect().also { window.getBoundsInScreen(it) }
        if (size.x <= 0 || size.y <= 0 || bounds.width() < size.x * 0.8 || bounds.height() < size.y * 0.7) {
            policy.reset()
            return
        }
        enqueue()
        val now = SystemClock.uptimeMillis()
        val stablePose = pose?.takeIf { now - poseAt >= 700 }
        val controls = if (stablePose != null) inspectControls(root) else null
        if (controls == null) {
            policy.reset()
            return
        }
        val enter = controls.enter.singleOrNull()
        val exit = controls.exit.singleOrNull()
        val restore = policy.observe(now, root.windowId, size.x > size.y, stablePose, controls.ad,
            enterReady = enter != null, exitReady = exit != null) ?: return
        val node = if (restore) enter else exit
        val active = service.rootInActiveWindow
        if (active?.windowId != root.windowId || active?.packageName?.toString() != PKG ||
            node == null || !node.refresh() || node.windowId != root.windowId || direction(node) != restore) return
        val latest = Point().also { display.getRealSize(it) }
        if ((latest.x > latest.y) != (size.x > size.y)) return
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
}
