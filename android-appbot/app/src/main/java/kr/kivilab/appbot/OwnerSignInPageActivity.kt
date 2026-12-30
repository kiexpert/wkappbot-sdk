package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * GitHub's device sign-in page inside AppBot, in its own process and WebView data directory: the browser that
 * `browser_*` callers drive lives in the main process and cannot see this page or its cookies. It runs only when the
 * enrollment screen starts it for a result, so no intent sent by a tool can bring up the signed-in session.
 *
 * The phone's password manager (Android Autofill) fills the sign-in fields; this screen never asks for or stores the
 * password. It types the device code, presses Continue after its own fill, presses Sign in once both fields are filled,
 * and presses Authorize only after its own fill. A code that arrives as a phone notification, for a two-factor or new-device
 * page, is typed and confirmed by [OwnerSignInCodeBridge]; no other control of those pages is touched.
 */
class OwnerSignInPageActivity : Activity() {
    private var web: WebView? = null
    private var filling = 0
    private var ownCodeFilled = false
    private var trace: OwnerSignInTraceSender? = null
    private var clientId = ""
    private val done = mutableSetOf<OwnerGitDeviceFlow.Press>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val code = OwnerGitDeviceFlow.clipboardCode(intent.getStringExtra(EXTRA_CODE))
        val target = intent.getStringExtra(EXTRA_PAGE) // the permission page, opened in place of the device-code page
        if (Build.VERSION.SDK_INT < 28 || (code == null && target == null) ||
            callingActivity?.className != OwnerGitEnrollmentActivity::class.java.name || !ownDataDirectory()) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        clientId = intent.getStringExtra(EXTRA_CLIENT).orEmpty()
        // Release builds: github.com. A debug build may stand in a loopback server for the emulator proof.
        val endpoints = GitHubEndpoints.current(this)
        if (target != null && !OwnerSignInPage.allows(target, endpoints.web)) { finish(); return }
        trace = OwnerSignInTraceSender(applicationContext, intent.getStringExtra(OwnerSignInCodeBridge.EXTRA_RUN))
        val view = WebView(this)
        web = view
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        // Autofill (Android 8+) takes part only when the view says so; the phone's password manager fills the fields.
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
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
        view.loadUrl(target ?: endpoints.verifyUrl, mapOf("Accept-Language" to "en")) // the labels this screen knows
        // The page never outlives the longest device code.
        view.postDelayed({ finish() }, OwnerSignInPage.MAX_OPEN_MS)
    }

    private fun arrived(view: WebView, url: String, web: String, code: String?) {
        OwnerSignInCodeBridge.pageArrived(this, view, url, web)
        trace?.note("page " + OwnerSignInTrace.path(OwnerGitDeviceFlow.pathOn(url, web)))
        for (after in longArrayOf(1_000L, 8_000L)) view.postDelayed({ // buttons are drawn and enabled after the load
            if (!isFinishing) view.evaluateJavascript(OwnerSignInTrace.buttonsScript()) { trace?.note(OwnerSignInTrace.buttonsLine(it)) }
        }, after)
        val page = OwnerGitDeviceFlow.page(url, web)
        if (page == OwnerGitDeviceFlow.Page.APPROVED) { setResult(RESULT_OK); finish(); return }
        val run = ++filling
        // With the permission page there is no code of this run: nothing is filled, so Continue and Authorize never follow.
        if (page == OwnerGitDeviceFlow.Page.DEVICE_CODE) { if (code != null) fill(view, web, code, run, 0, confirms = 0); return }
        val signIn = OwnerGitDeviceFlow.signInPage(url, clientId, web)
        if (signIn == OwnerGitDeviceFlow.SignInPage.LOGIN) view.evaluateJavascript(OwnerGitDeviceFlow.focusLoginScript()) {}
        OwnerGitDeviceFlow.decide(page, signIn, ownCodeFilled, done)?.let { press(view, code, run, 0, it) }
    }

    /**
     * Types the code, never presses anything here. The boxes are rendered after the load, so an empty page is asked again
     * for [FILL_ATTEMPTS] looks (24 s). After `filled` the page is read back 400, 900 and 1500 ms after the fill, so a
     * late redraw that empties the boxes is filled again. A newer page change ends the older run. Only after the last
     * read-back does this run know its own code is in, and only then may Continue follow.
     */
    private fun fill(view: WebView, web: String, code: String, run: Int, attempt: Int, confirms: Int) {
        if (run != filling || isFinishing) return
        view.evaluateJavascript(OwnerGitDeviceFlow.fillCodeScript(code)) { answer ->
            val filled = answer == "\"filled\""
            trace?.note("fill " + OwnerGitDeviceFlow.answer(answer).take(12))
            val wait = when {
                filled -> CONFIRM_GAPS_MS.getOrNull(confirms)
                answer != "\"already\"" && attempt < FILL_ATTEMPTS -> FILL_WAIT_MS
                else -> null
            }
            if (wait != null) {
                if (run == filling && !isFinishing && OwnerGitDeviceFlow.page(view.url, web) == OwnerGitDeviceFlow.Page.DEVICE_CODE)
                    view.postDelayed({ fill(view, web, code, run, attempt + 1, if (filled) confirms + 1 else 0) }, wait)
            } else if (filled) {
                ownCodeFilled = true
                press(view, code, run, 0, OwnerGitDeviceFlow.Press.CONTINUE)
            }
        }
    }

    /** One press, retried while the page is not ready (the autofill or the owner's tap may still be coming). */
    private fun press(view: WebView, code: String?, run: Int, attempt: Int, kind: OwnerGitDeviceFlow.Press) {
        if (run != filling || isFinishing || kind in done) return
        view.evaluateJavascript(OwnerGitDeviceFlow.pressScript(kind, code)) { answer ->
            trace?.note("press ${kind.name.lowercase()} " + OwnerGitDeviceFlow.answer(answer).take(12))
            when (OwnerGitDeviceFlow.answer(answer)) {
                "pressed" -> {
                    done += kind
                    if (kind == OwnerGitDeviceFlow.Press.SIGN_IN) getSystemService(AutofillManager::class.java)?.commit()
                }
                "not-ready" -> { // the autofill, the owner's tap or a button the page has not enabled yet
                    if (attempt < PRESS_ATTEMPTS && run == filling && !isFinishing)
                        view.postDelayed({ press(view, code, run, attempt + 1, kind) }, FILL_WAIT_MS)
                }
                else -> Unit // the page stays open for the owner
            }
        }
    }

    override fun onDestroy() {
        OwnerSignInCodeBridge.pageClosed()
        trace?.close()
        web?.destroy()
        web = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_CLIENT = "client"
        const val EXTRA_PAGE = "page"
        private const val FILL_ATTEMPTS = 60
        /** Between a fill and its read-backs at 400, 900 and 1500 ms (from #1644). */
        private val CONFIRM_GAPS_MS = longArrayOf(400L, 500L, 600L)
        /** 150 x 400 ms = 60 s: enough for the phone's saved-password suggestion to be tapped and filled. */
        private const val PRESS_ATTEMPTS = 150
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
