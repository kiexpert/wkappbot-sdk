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
        // Mirrors the skippable YouTube ad captured on a real phone (2026-12-14, DeX):
        //   watch_player (desc) > player_overlays (clickable)
        //     > skip_ad_button (FrameLayout, clickable)
        //       > skip_ad_button_container (LinearLayout, desc, not clickable)
        //         > skip_ad_button_text (TextView, text, not clickable)
        //     > ad_progress_text (clickable, "Sponsored . 1/2 . 0:18" form, has digits)
        // Two labelled nodes sit under one clickable control two levels up: the shape the one-node
        // fixture this replaces could not catch (PR 799 stopped on it). Labels are YouTube's own.
        val label = TextView(this).apply {
            id = R.id.skip_ad_button_text
            text = "\uAC74\uB108\uB6F0\uAE30"
            textSize = 24f
            setTextColor(Color.WHITE)
        }
        val labelRow = LinearLayout(this).apply {
            id = R.id.skip_ad_button_container
            contentDescription = "\uAD11\uACE0 \uAC74\uB108\uB6F0\uAE30"
            addView(label)
        }
        val button = FrameLayout(this).apply {
            id = R.id.skip_ad_button
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.DKGRAY)
            addView(labelRow)
            isClickable = true
            // After the press the fixture closes itself: a lingering window labelled "Skipped" still matches the
            // skip label and would be re-clicked from the other windows the service now searches.
            setOnClickListener {
                isClickable = false
                labelRow.contentDescription = null
                YoutubeSkipAd.markFixtureClicked(this@DebugSkipAdFixtureActivity, display?.displayId ?: -1)
                // keep_open: no layout change after the press either. The "Done" text relayout (and the finish below) are the only things this
                // window does after the click, and on a real secondary display the top focus left display 0 about 1 s after the click
                // (CI run 50510445515, round 1) with the press already done: a relayout of a focusable window lets the window manager
                // re-elect the focused display. The clicked state is still observable (isClickable=false, description removed, markFixtureClicked).
                if (!intent.getBooleanExtra("keep_open", false)) label.text = "Done"
                // keep_open: stay on screen after the press. Finishing hands the focus of a REAL secondary display to its launcher
                // (CI run 50506833775: display 0 -> 3 about 1.7 s after the click, SecondaryDisplayLauncher focused), which is not the press.
                // The clicked button is already non-clickable and has no description, so nothing re-clicks it.
                if (!intent.getBooleanExtra("keep_open", false)) postDelayed({ finish() }, 300)
            }
        }
        val progress = TextView(this).apply {
            id = R.id.ad_progress_text
            text = "Sponsored \u00B7 1/2 \u00B7 0:18"
            setTextColor(Color.WHITE)
            isClickable = true
        }
        val overlays = LinearLayout(this).apply {
            id = R.id.player_overlays
            orientation = LinearLayout.VERTICAL
            isClickable = true
            addView(progress)
        }
        val player = FrameLayout(this).apply {
            id = R.id.watch_player
            contentDescription = "Video player"
            setBackgroundColor(Color.BLACK)
            addView(overlays)
        }
        setContentView(player)
        // delay_ms: show the button late, so a test can first move focus to another window and prove
        // the press still lands in this unfocused one (DeX / split / freeform).
        val delay = intent.getLongExtra("delay_ms", 0L)
        val show = Runnable {
            overlays.addView(button)
            YoutubeSkipAd.markFixtureShown(this, overlays.display?.displayId ?: -1)
        }
        if (delay > 0) overlays.postDelayed(show, delay) else show.run()
    }
}
