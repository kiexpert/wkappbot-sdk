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
    private var tab: Button? = null
    private var ownerFinished = false
    private var priorAutofillMode: Int? = null
    private var displayedView: android.webkit.WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val banner = TextView(this).apply { setPadding(24, 24, 24, 24); textSize = 15f }
        val done = Button(this).apply {
            text = getString(R.string.browser_done)
            setOnClickListener { ownerFinished = true; finish() }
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
        setContentView(root)
        show(intent.getStringExtra("reason"), banner)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show(intent.getStringExtra("reason"), root?.getChildAt(0) as? TextView)
    }

    private fun show(reason: String?, banner: TextView?) {
        val privateLogin = BrowserController.privateLoginActive()
        banner?.text = if (privateLogin) getString(R.string.browser_private_banner)
            else getString(R.string.browser_banner, reason ?: "")
        tab?.isEnabled = !privateLogin
        val w = BrowserController.webView(this)
        displayedView = w
        (w.parent as? ViewGroup)?.removeView(w)
        if (android.os.Build.VERSION.SDK_INT >= 26 && privateLogin && priorAutofillMode == null) {
            priorAutofillMode = w.importantForAutofill
            // Leave matching, consent and input to Android's configured provider.
            w.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_YES
        }
        w.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                BrowserController.browserOwnerInteracting()
                BrowserController.takeOver(reason ?: "직접 조작")
                refreshTab()
            }
            false // the owner's first touch still goes to the page
        }
        root?.addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        BrowserController.browserVisible()
        refreshTab()
    }

    private fun refreshTab() {
        val title = displayedView?.title?.take(60)?.ifBlank { null } ?: "브라우저 탭"
        tab?.text = if (BrowserController.privateLoginActive()) getString(R.string.browser_private_login)
            else if (BrowserController.humanReason == null) "$title · 앱봇 조작 중"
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

    override fun onDestroy() {
        // A stale finishing Activity must not end the handoff shown by a different Activity.
        displayedView?.takeIf { it.parent === root }?.let { w ->
            w.setOnTouchListener(null)
            if (android.os.Build.VERSION.SDK_INT >= 26)
                priorAutofillMode?.let { old -> w.importantForAutofill = old }
            priorAutofillMode = null
            root?.removeView(w)
            if (isFinishing) BrowserController.humanDoneFrom(w, ownerFinished)
        }
        displayedView = null
        super.onDestroy()
    }
}
