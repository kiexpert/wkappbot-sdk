package kr.kivilab.appbot

import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Foreground face of [BrowserController]'s WebView. Shown only when a human step is needed
 * (login, captcha, SMS code): the owner types into the page himself, then taps Done and the
 * WebView goes back offscreen with the same session.
 */
class BrowserActivity : AppCompatActivity() {
    private var root: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val banner = TextView(this).apply { setPadding(24, 24, 24, 24); textSize = 15f }
        val done = Button(this).apply {
            text = getString(R.string.browser_done)
            setOnClickListener { BrowserController.humanDone(); finish() }
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(banner)
            addView(done)
        }
        setContentView(root)
        show(intent.getStringExtra("reason"), banner)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show(intent.getStringExtra("reason"), root?.getChildAt(0) as? TextView)
    }

    private fun show(reason: String?, banner: TextView?) {
        banner?.text = getString(R.string.browser_banner, reason ?: "")
        val w = BrowserController.webView(this)
        (w.parent as? ViewGroup)?.removeView(w)
        root?.addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    override fun onPause() { super.onPause(); BrowserController.release() }

    override fun onDestroy() {
        // Detach so the WebView survives (offscreen) for the next MCP call.
        BrowserController.webView(this).let { (it.parent as? ViewGroup)?.removeView(it) }
        super.onDestroy()
    }
}
