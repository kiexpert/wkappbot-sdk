package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug-only fixture for the YouTube Skip-ad presser (see YoutubeSkipAd's own doc comment): shows
 * a "Skip ad" control so CI can prove the accessibility-driven press lands within one
 * second, without a real YouTube install on the emulator image. Launched directly by
 * android-appbot-mcp-check.sh via `am start`; YoutubeSkipAd.setDebugFixtureMode makes
 * AppBotA11yService treat this Activity's own foreground package (this debug app itself) as an
 * eligible skip-ad target.
 */
class DebugSkipAdFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Shaped like real YouTube, not like a single button: a clickable container labelled
        // "Skip ad" holding a non-clickable row whose TextView reads "Skip". Two nodes carry the
        // label and the text sits two levels under the clickable control; the one-node fixture
        // this replaces could not catch the PR 799 regression that stopped on exactly that.
        val label = TextView(this).apply {
            text = "Skip"
            textSize = 24f
            setTextColor(Color.WHITE)
        }
        val row = LinearLayout(this).apply { addView(label) }
        val button = FrameLayout(this).apply {
            contentDescription = "Skip ad"
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.DKGRAY)
            addView(row)
            isClickable = true
            // After the press the fixture closes itself: a lingering window labelled "Skipped" still matches the
            // skip label and would be re-clicked from the other windows the service now searches.
            setOnClickListener {
                isClickable = false
                contentDescription = null
                YoutubeSkipAd.markFixtureClicked(this@DebugSkipAdFixtureActivity, display?.displayId ?: -1)
                label.text = "Done"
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
