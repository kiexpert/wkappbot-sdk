package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug-only fixture for the YouTube Skip-ad presser (see YoutubeSkipAd's own doc comment): shows
 * a single "Skip Ad" button so CI can prove the accessibility-driven press lands within one
 * second, without a real YouTube install on the emulator image. Launched directly by
 * android-appbot-mcp-check.sh via `am start`; YoutubeSkipAd.setDebugFixtureMode makes
 * AppBotA11yService treat this Activity's own foreground package (this debug app itself) as an
 * eligible skip-ad target.
 */
class DebugSkipAdFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val button = TextView(this).apply {
            contentDescription = "skip_ad_fixture_button"
            text = "Skip Ad"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.DKGRAY)
            isClickable = true
            setOnClickListener { text = "Skipped" }
        }
        setContentView(
            LinearLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                addView(button)
            }
        )
        val delayMs = intent.getIntExtra("reveal_delay_ms", 0).coerceIn(0, 15_000)
        if (delayMs == 0) {
            YoutubeSkipAd.markFixtureShown(this)
        } else {
            button.visibility = View.INVISIBLE
            button.postDelayed({
                YoutubeSkipAd.markFixtureShown(this)
                button.visibility = View.VISIBLE
            }, delayMs.toLong())
        }
    }
}
