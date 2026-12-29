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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val code = OwnerGitDeviceFlow.clipboardCode(intent.getStringExtra(EXTRA_CODE))
        if (Build.VERSION.SDK_INT < 28 || code == null ||
            callingActivity?.className != OwnerGitEnrollmentActivity::class.java.name || !ownDataDirectory()) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val view = WebView(this)
        web = view
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) =
                request.isForMainFrame && !OwnerSignInPage.allows(request.url.toString())

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                if (!OwnerSignInPage.allows(url)) v.stopLoading()
            }

            override fun onPageFinished(v: WebView, url: String) {
                when (OwnerGitDeviceFlow.page(url)) {
                    OwnerGitDeviceFlow.Page.DEVICE_CODE -> fill(v, code, 0)
                    OwnerGitDeviceFlow.Page.APPROVED -> { setResult(RESULT_OK); finish() }
                    OwnerGitDeviceFlow.Page.OTHER -> Unit
                }
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean { finish(); return true }
        }
        setContentView(view)
        view.loadUrl(GitHubOwnerAuth.VERIFY_URL)
        // The page never outlives the longest device code.
        view.postDelayed({ finish() }, OwnerSignInPage.MAX_OPEN_MS)
    }

    /** Types the code, never presses anything; the field can render just after the load. */
    private fun fill(view: WebView, code: String, attempt: Int) {
        view.evaluateJavascript(OwnerGitDeviceFlow.fillCodeScript(code)) { answer ->
            if (answer == "\"no-field\"" && attempt < 3 && !isFinishing &&
                OwnerGitDeviceFlow.page(view.url) == OwnerGitDeviceFlow.Page.DEVICE_CODE)
                view.postDelayed({ fill(view, code, attempt + 1) }, 500)
        }
    }

    override fun onDestroy() {
        web?.destroy()
        web = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        private var separated = false

        /** False when this process could not get its own WebView directory: then the page is not shown at all. */
        private fun ownDataDirectory(): Boolean {
            if (!separated && Build.VERSION.SDK_INT >= 28)
                separated = runCatching { WebView.setDataDirectorySuffix("owner_signin") }.isSuccess
            return separated
        }
    }
}
