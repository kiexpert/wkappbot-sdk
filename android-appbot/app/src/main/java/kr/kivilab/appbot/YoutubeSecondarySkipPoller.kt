package kr.kivilab.appbot

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display

internal object YoutubeSecondarySkipPolicy {
    fun isSecondary(displayId: Int): Boolean = displayId > Display.DEFAULT_DISPLAY
    fun shouldRun(enabled: Boolean, displays: IntArray): Boolean =
        enabled && displays.any(::isSecondary)
}

/** Only runs while the existing skip-ad feature is enabled and a secondary display is present. */
internal class YoutubeSecondarySkipPoller(private val service: AppBotA11yService) : DisplayManager.DisplayListener {
    private val handler = Handler(Looper.getMainLooper())
    private val manager = service.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private var registered = false
    private val tick = Runnable { scan() }

    fun start() {
        if (registered || Build.VERSION.SDK_INT < 30 || manager == null) return
        manager.registerDisplayListener(this, handler)
        registered = true
    }

    fun stop() {
        if (!registered) return
        registered = false
        manager?.unregisterDisplayListener(this)
        handler.removeCallbacks(tick)
    }

    fun refresh() {
        if (Looper.myLooper() != handler.looper) {
            handler.post { refresh() }
            return
        }
        handler.removeCallbacks(tick)
        if (enabled()) handler.post(tick)
    }

    override fun onDisplayAdded(displayId: Int) = refresh()
    override fun onDisplayRemoved(displayId: Int) = refresh()
    override fun onDisplayChanged(displayId: Int) = refresh()

    private fun enabled(): Boolean = registered && YoutubeSecondarySkipPolicy.shouldRun(
        YoutubeSkipAd.isEnabled(service),
        runCatching { manager?.displays?.map { it.displayId }?.toIntArray() }.getOrNull() ?: intArrayOf()
    )

    private fun scan() {
        if (!enabled()) return
        // The display may disconnect between enumeration and the framework window call.
        runCatching { service.scanSecondarySkipAds() }
        if (enabled()) handler.postDelayed(tick, 250L)
    }
}
