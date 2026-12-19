package kr.kivilab.appbot

import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/**
 * Foreground face of [BrowserController]'s WebView. Shown only when a human step is needed
 * (login, captcha, SMS code): the owner types into the page himself, then taps Done and the
 * WebView goes back offscreen with the same session.
 */
class BrowserActivity : AppCompatActivity() {
    private var root: LinearLayout? = null
    private var tab: Button? = null
    private var browserHost: BrowserWindowHost? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val banner = TextView(this).apply { setPadding(24, 24, 24, 24); textSize = 15f }
        val done = Button(this).apply {
            text = getString(R.string.browser_done)
            setOnClickListener { finishHandoff() }
        }
        val tabHeader = Button(this).apply {
            setOnClickListener {
                BrowserController.humanDone()
                refreshTab()
            }
        }
        tab = tabHeader
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(banner)
            addView(tabHeader)
            addView(done)
        }
        browserHost = BrowserWindowHost(this).also {
            root?.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (browserHost?.closeActive() != true) finishHandoff() }
        })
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
        browserHost?.show(w) {
            BrowserController.takeOver(reason ?: "직접 조작")
            refreshTab()
        }
        refreshTab()
    }

    private fun refreshTab() {
        val title = BrowserController.webView(this).title?.take(60)?.ifBlank { null } ?: "브라우저 탭"
        tab?.text = if (BrowserController.humanReason == null) "$title · 앱봇 조작 중"
            else "$title · 눌러서 앱봇에 맡기기"
    }

    // Android 10+ also reports focus changes between visible split-screen / DeX activities.
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (!isTopResumedActivity) BrowserController.appLostFocus(this)
    }

    override fun onStop() {
        super.onStop()
        // Android 8/9 lack top-resumed callbacks. Don't release just for a window/IME popup.
        if (android.os.Build.VERSION.SDK_INT < 29) BrowserController.appLostFocus(this)
    }

    override fun onResume() {
        super.onResume()
        refreshTab()
    }

    override fun onPause() { super.onPause(); BrowserController.release() }

    private fun finishHandoff() {
        if (browserHost?.ownsPage() == true) {
            browserHost?.detachPage()
            BrowserController.humanDone()
        }
        finish()
    }

    override fun onDestroy() {
        val ownedPage = browserHost?.ownsPage() == true
        browserHost?.detachPage()
        if (isFinishing && ownedPage) BrowserController.humanDone()
        super.onDestroy()
    }
}
