package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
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
            contentDescription = "Synthetic advertisement control"
            text = "Skip Ad"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.DKGRAY)
            isClickable = true
            // After the press the fixture closes itself: a lingering window labelled "Skipped" still matches the
            // skip label and would be re-clicked from the other windows the service now searches.
            setOnClickListener {
                isClickable = false
                YoutubeSkipAd.markFixtureClicked(this@DebugSkipAdFixtureActivity, display?.displayId ?: -1)
                text = "Done"
                postDelayed({ finish() }, 300)
            }
        }
        val container = LinearLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(container)
        // delay_ms: show the button late, so a test can first move focus to another window and prove
        // the press still lands in this unfocused one (DeX / split / freeform).
        val delay = intent.getLongExtra("delay_ms", 0L)
        val show = Runnable {
            container.addView(button)
            YoutubeSkipAd.markFixtureShown(this, container.display?.displayId ?: -1)
        }
        if (delay > 0) container.postDelayed(show, delay) else show.run()
    }
}
