package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * GitHub's device sign-in page inside AppBot, in its own process and WebView data directory: the browser that
 * `browser_*` callers drive lives in the main process and cannot see this page or its cookies. It runs only when the
 * enrollment screen starts it for a result, so no intent sent by a tool can bring up the signed-in session.
 */
class OwnerSignInPageActivity : Activity() {
    private var web: WebView? = null
    private var filling = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val code = OwnerGitDeviceFlow.clipboardCode(intent.getStringExtra(EXTRA_CODE))
        if (Build.VERSION.SDK_INT < 28 || code == null ||
            callingActivity?.className != OwnerGitEnrollmentActivity::class.java.name || !ownDataDirectory()) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Release builds: github.com. A debug build may stand in a loopback server for the emulator proof.
        val endpoints = GitHubEndpoints.current(this)
        val view = WebView(this)
        web = view
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) =
                request.isForMainFrame && !OwnerSignInPage.allows(request.url.toString(), endpoints.web)

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                if (!OwnerSignInPage.allows(url, endpoints.web)) v.stopLoading()
            }

            override fun onPageFinished(v: WebView, url: String) = arrived(v, url, endpoints.web, code)

            // The page also moves without a load (the account picker, the success screen).
            override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) = arrived(v, url, endpoints.web, code)

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean { finish(); return true }
        }
        setContentView(view)
        view.loadUrl(endpoints.verifyUrl)
        // The page never outlives the longest device code.
        view.postDelayed({ finish() }, OwnerSignInPage.MAX_OPEN_MS)
    }

    private fun arrived(view: WebView, url: String, web: String, code: String) {
        when (OwnerGitDeviceFlow.page(url, web)) {
            OwnerGitDeviceFlow.Page.DEVICE_CODE -> fill(view, web, code, ++filling, 0, confirmed = false)
            OwnerGitDeviceFlow.Page.APPROVED -> { setResult(RESULT_OK); finish() }
            OwnerGitDeviceFlow.Page.OTHER -> filling++
        }
    }

    /**
     * Types the code, never presses anything. The boxes are rendered after the load, so an empty page is asked again;
     * one look after `filled` catches a page that re-rendered them empty. A newer page change ends the older run.
     */
    private fun fill(view: WebView, web: String, code: String, run: Int, attempt: Int, confirmed: Boolean) {
        if (run != filling || isFinishing) return
        view.evaluateJavascript(OwnerGitDeviceFlow.fillCodeScript(code)) { answer ->
            val filled = answer == "\"filled\""
            val again = if (filled) !confirmed else answer != "\"already\""
            if (again && attempt < FILL_ATTEMPTS && run == filling && !isFinishing &&
                OwnerGitDeviceFlow.page(view.url, web) == OwnerGitDeviceFlow.Page.DEVICE_CODE)
                view.postDelayed({ fill(view, web, code, run, attempt + 1, confirmed = filled) }, FILL_WAIT_MS)
        }
    }

    override fun onDestroy() {
        web?.destroy()
        web = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        private const val FILL_ATTEMPTS = 30
        private const val FILL_WAIT_MS = 400L
        private var separated = false

        /** False when this process could not get its own WebView directory: then the page is not shown at all. */
        private fun ownDataDirectory(): Boolean {
            if (!separated && Build.VERSION.SDK_INT >= 28)
                separated = runCatching { WebView.setDataDirectorySuffix("owner_signin") }.isSuccess
            return separated
        }
    }
}
