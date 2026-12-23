package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File

/**
 * Debug-only fixture for coordinate taps under an overlapping window: two labels that are not clickable (so
 * a11y_click needs its gesture rung), "covered-target" with a second window of this activity lying over it, and
 * "open-target" with nothing over it. Every touch-down is appended to files/covered-taps.log ("cover", "open"
 * or "under"), so CI reads which window really received a gesture. Never present in a release build.
 */
class DebugCoveredFixtureActivity : Activity() {
    private var cover: View? = null
    private lateinit var covered: TextView
    private val log: File get() = File(filesDir, "covered-taps.log")

    private fun label(name: String, mark: String, color: Int) = TextView(this).apply {
        text = name
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setBackgroundColor(color)
        setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) log.appendText(mark + "\n")
            true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log.writeText("")
        val m = resources.displayMetrics
        fun place(top: Int) = FrameLayout.LayoutParams(m.widthPixels / 2, m.heightPixels / 12).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = top
        }
        covered = label("covered-target", "under", Color.DKGRAY)
        setContentView(FrameLayout(this).apply {
            addView(covered, place(m.heightPixels / 5))
            addView(label("open-target", "open", Color.BLUE), place(m.heightPixels / 2))
        })
    }

    /** The cover goes up once the activity's own window is laid out, so it can be placed over the label. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || cover != null) return
        covered.post {
            if (cover != null || isFinishing || isDestroyed) return@post
            val at = IntArray(2)
            covered.getLocationOnScreen(at)
            val pad = 20
            // Not focusable and not modal: the activity keeps focus, and Android keeps exposing the window below.
            val params = WindowManager.LayoutParams(
                covered.width + 2 * pad, covered.height + 2 * pad,
                WindowManager.LayoutParams.TYPE_APPLICATION,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = at[0] - pad
                y = at[1] - pad
                if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            }
            val view = label("cover-window", "cover", Color.RED)
            windowManager.addView(view, params)
            cover = view
        }
    }

    override fun onDestroy() {
        cover?.let { windowManager.removeViewImmediate(it) }
        cover = null
        super.onDestroy()
    }
}
