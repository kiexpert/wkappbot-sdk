package kr.kivilab.appbot

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import kr.kivilab.appbot.BrowserHandoffProgress.Stage
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The owner's dedicated in-app browser (a Chromium WebView) driven through MCP.
 *
 * It is the owner's own browser on the owner's own phone: logins are typed by the owner and live
 * in the WebView's persistent cookie store. It runs offscreen (never attached to a window) until a
 * human step is needed; [needHuman] then pops [BrowserActivity] and re-parents this same WebView
 * into it, so the session carries over. Debug builds expose local CDP only outside owner mode.
 */
object BrowserController {
    private val main = Handler(Looper.getMainLooper())
    @SuppressLint("StaticFieldLeak") // application-context WebView; re-parented into BrowserActivity
    private var web: WebView? = null
    private var hasRequestedNavigation = false // main thread only
    @Volatile private var loadLatch: CountDownLatch? = null
    @Volatile private var loadError: String? = null
    private val ownership = BrowserOwnership()
    private val handoff = BrowserHandoffProgress(SystemClock::elapsedRealtime)
    internal data class ExtraTab(val id: Int, val label: String)
    private data class ExtraPage(var tab: ExtraTab, val view: WebView, val owner: BrowserOwnership, var lastUsed: Long)
    private val extra = linkedMapOf<Int, ExtraPage>()
    private val _extraTabs = mutableStateListOf<ExtraTab>()
    internal val extraTabs: List<ExtraTab> get() = _extraTabs
    private var tabClock = 0L
    private var visibleExtra: Int? = null
    val humanReason: String? get() = ownership.ownerReason

    private const val SDK_HOME = "https://kiexpert.github.io/wkappbot-sdk/"
    private const val W = 1080
    private const val H = 1920

    private fun <T> onMain(timeoutMs: Long = 30_000, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val out = AtomicReference<Any?>(); val err = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        main.post { try { out.set(block()) } catch (t: Throwable) { err.set(t) } finally { done.countDown() } }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw IllegalStateException("browser timed out after ${timeoutMs}ms")
        err.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST") return out.get() as T
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun view(ctx: Context): WebView {
        web?.let { return it }
        updateDebugging()
        val w = WebView(ctx.applicationContext)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true // persistent logins (localStorage) + cookies
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                if (v !== web) return
                handoff.record(Stage.NAVIGATION_STARTED)
            }
            override fun onPageFinished(v: WebView, url: String) {
                if (v !== web) return
                CookieManager.getInstance().flush()
                handoff.record(Stage.PAGE_READY)
                loadLatch?.countDown()
            }
            override fun onReceivedError(v: WebView, req: android.webkit.WebResourceRequest, e: android.webkit.WebResourceError) {
                if (v !== web) return
                if (req.isForMainFrame) {
                    handoff.record(Stage.NAVIGATION_FAILED)
                    loadError = "${e.errorCode} ${e.description}"
                    loadLatch?.countDown()
                }
            }

            override fun onReceivedHttpError(v: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (v !== web) return
                if (request.isForMainFrame) handoff.record(Stage.NAVIGATION_FAILED)
            }
        }
        w.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, W, H)
        web = w
        return w
    }

    /** The activity takes the live WebView out of / back into the controller. */
    internal fun webView(ctx: Context): WebView = onMain { view(ctx) }
    internal fun sdkTabView(ctx: Context): WebView = onMain {
        val page = view(ctx)
        openDefaultIfUnused(ctx)
        page
    }

    private fun openDefaultIfUnused(ctx: Context) {
        if (!hasRequestedNavigation) {
            view(ctx).loadUrl(SDK_HOME)
            hasRequestedNavigation = true
        }
    }

    internal fun release() { onMain { CookieManager.getInstance().flush() } }

    private fun requireAgentControl() {
        check(humanReason == null) { "사용자가 브라우저를 조작 중이에요." }
    }

    private fun updateDebugging() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG && humanReason == null && extra.values.none { it.owner.ownerReason != null })
    }

    /** The page and input owner behind a slot: 1 = the SDK tab, 2..9 = the numbered tabs of `cdp open --tab N`. Main thread only. */
    private fun target(ctx: Context, slot: Int, dataOnly: Boolean): Pair<WebView, BrowserOwnership> {
        val (v, o) = if (slot == 1) view(ctx) to ownership
            else extra[slot]?.let { it.view to it.owner } ?: error("no browser tab in slot $slot")
        check(o.ownerReason == null) { "사용자가 브라우저를 조작 중이에요." }
        // The CDP seam reaches only a data:text/html page (opaque origin): it never runs script in a logged-in site.
        if (dataOnly) check(CdpAdapter.isDataPage(v.url)) { "the cdp seam serves data:text/html pages only (slot $slot is not one)" }
        return v to o
    }

    private fun evalRaw(ctx: Context, js: String, timeoutMs: Long = 15_000, slot: Int = 1, dataOnly: Boolean = false): String {
        val res = AtomicReference<String>(); val done = CountDownLatch(1)
        onMain {
            val (v, o) = target(ctx, slot, dataOnly)
            val epoch = o.epoch
            v.evaluateJavascript(js) { value ->
                if (o.accepts(epoch)) res.set(value)
                done.countDown()
            }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw IllegalStateException("eval timed out")
        return res.get() ?: throw IllegalStateException("브라우저 조작이 중단됐어요.")
    }

    /** Slots with a live page, for `cdp ports`: (slot, current url or null). */
    internal fun slotPages(ctx: Context): List<Pair<Int, String?>> = onMain {
        listOf(1 to web?.url) + extra.values.map { it.tab.id to it.view.url }
    }

    internal fun openCdp(ctx: Context, route: BrowserOpenRoute, controlReturn: ((Int) -> Unit)? = null): JSONObject {
        if (route.slot == 1) return open(ctx, route.url, controlReturn).put("tabId", "sdk").put("slot", 1).put("created", false)
        return onMain {
            val id = BrowserTabSlots.select(route.slot, extra.values.map {
                BrowserTabSlots.Slot(it.tab.id, it.lastUsed, visibleExtra == it.tab.id, it.owner.ownerReason != null)
            }) ?: error("덮어쓸 수 있는 브라우저 탭이 없어요.")
            val tab = ExtraTab(id, if (CdpAdapter.isDataPage(route.url)) "data page" else java.net.URI(route.url).host.take(45))
            val current = extra[id]
            if (current != null) {
                current.view.loadUrl(route.url)
                current.owner.bindControlReturn(controlReturn?.let { callback -> { callback(id) } })
                current.lastUsed = ++tabClock
                current.tab = tab
                _extraTabs[_extraTabs.indexOfFirst { it.id == id }] = tab
                return@onMain JSONObject().put("tabId", "web-$id").put("slot", id)
                    .put("created", false).put("finished", false)
            }
            val page = WebView(ctx.applicationContext)
            page.settings.javaScriptEnabled = true
            page.settings.domStorageEnabled = true
            page.settings.allowFileAccess = false
            page.settings.allowContentAccess = false
            page.webViewClient = WebViewClient() // Keep valid web navigation in this detached tab.
            try {
                page.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
                page.layout(0, 0, W, H)
                page.loadUrl(route.url)
            } catch (e: Exception) {
                page.destroy()
                throw e
            }
            val tabOwnership = BrowserOwnership().apply { bindControlReturn(controlReturn?.let { callback -> { callback(id) } }) }
            extra[id] = ExtraPage(tab, page, tabOwnership, ++tabClock)
            val insertion = _extraTabs.indexOfFirst { it.id > id }
            if (insertion < 0) _extraTabs.add(tab) else _extraTabs.add(insertion, tab)
            JSONObject().put("tabId", "web-$id").put("slot", id).put("created", true).put("finished", false)
        }
    }

    internal fun selectExtraTab(id: Int) = onMain {
        extra[id]?.let {
            if (visibleExtra != id) it.lastUsed = ++tabClock
            visibleExtra = id
        }
    }
    internal fun extraTabView(id: Int): WebView? = onMain {
        extra[id]?.let {
            if (visibleExtra != id) it.lastUsed = ++tabClock
            visibleExtra = id
            it.view
        }
    }
    internal fun hideExtraTab(id: Int) = onMain {
        if (visibleExtra == id) visibleExtra = null
    }
    internal fun takeExtraTab(id: Int) = onMain {
        if (extra[id]?.owner?.takeOver("직접 조작") == true) updateDebugging()
    }
    internal fun resumeExtraTab(id: Int) = onMain {
        if (extra[id]?.owner?.resumeAgent() == true) updateDebugging()
    }
    internal fun closeExtraTab(id: Int) = onMain {
        if (visibleExtra == id) visibleExtra = null
        val page = extra.remove(id)
        if (page != null) {
            (page.view.parent as? android.view.ViewGroup)?.removeView(page.view)
            page.view.setOnTouchListener(null)
            page.view.destroy()
            _extraTabs.remove(page.tab)
            updateDebugging()
        }
    }

    /** Load [url], wait for the main-frame load, and report status / title / chat textarea. */
    fun open(ctx: Context, url: String, controlReturn: ((Int) -> Unit)? = null): JSONObject {
        require(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("data:text/html")) { "url must be http(s) or data:text/html" }
        val latch = CountDownLatch(1)
        val openingView = onMain {
            requireAgentControl()
            loadError = null
            loadLatch = latch
            val page = view(ctx)
            page.loadUrl(url)
            ownership.bindControlReturn(controlReturn?.let { callback -> { callback(1) } })
            hasRequestedNavigation = true
            page
        }
        val finished = latch.await(45, TimeUnit.SECONDS)
        val r = JSONObject().put("url", url).put("finished", finished)
            .put("authenticationVerified", false)
        if (onMain { web !== openingView }) return r.put("error", "page_replaced").put("navigationState", "navigation_failed")
        loadError?.let { return r.put("error", it).put("navigationState", "navigation_failed") }
        r.put("navigationState", if (finished) "load_finished" else "load_timed_out")
        // Navigation Timing L2 carries the main document's HTTP status (Chromium 109+).
        r.put("status", evalRaw(ctx, "(performance.getEntriesByType('navigation')[0]||{}).responseStatus||0").toIntOrNull() ?: 0)
        r.put("title", JSONObject("{\"t\":${evalRaw(ctx, "document.title")}}").optString("t"))
        r.put("hasTextarea", evalRaw(ctx, "!!document.querySelector('textarea')") == "true")
        return r
    }

    fun eval(ctx: Context, js: String, slot: Int = 1, dataOnly: Boolean = false): String = evalRaw(ctx, js, 15_000, slot, dataOnly)

    private fun q(s: String) = JSONObject.quote(s)

    /** Click via the DOM (works offscreen). */
    fun click(ctx: Context, selector: String, slot: Int = 1, dataOnly: Boolean = false): String =
        evalRaw(ctx, "(function(){var e=document.querySelector(${q(selector)});if(!e)return 'no match';e.click();return 'clicked'})()", 15_000, slot, dataOnly)

    /** Type via the native value setter + input event so React-style editors see it. */
    fun type(ctx: Context, selector: String, text: String, slot: Int = 1, dataOnly: Boolean = false): String = evalRaw(ctx, """(function(){
        var e=document.querySelector(${q(selector)});if(!e)return 'no match';e.focus();
        var p=e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
        if(e.isContentEditable){e.textContent=${q(text)}}
        else{Object.getOwnPropertyDescriptor(p,'value').set.call(e,${q(text)})}
        e.dispatchEvent(new Event('input',{bubbles:true}));return 'typed'})()""", 15_000, slot, dataOnly)

    /** PNG of the current page, base64. Draws the (offscreen or foreground) WebView into a bitmap. */
    fun screenshot(ctx: Context, slot: Int = 1, dataOnly: Boolean = false): String = onMain {
        val (w, _) = target(ctx, slot, dataOnly)
        val bw = if (w.width > 0) w.width else W
        val bh = if (w.height > 0) w.height else H
        val bmp = Bitmap.createBitmap(bw / 2, bh / 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.scale(0.5f, 0.5f); w.draw(c)
        val bos = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 90, bos)
        Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    /** HTTPS sign-in stays owner-controlled across app switches until the owner returns/cancels. */
    fun protectedLogin(ctx: Context, caller: String): JSONObject = onMain {
        requireAgentControl()
        val url = view(ctx).url.orEmpty()
        val origin = runCatching { java.net.URI(url) }.getOrNull()
        require(origin?.scheme == "https" && !origin.host.isNullOrEmpty() && origin.userInfo == null) {
            "Open the intended HTTPS sign-in page before requesting protected login."
        }
        val token = handoff.begin(caller)
        protectedUiActive = true
        try {
            needHuman(ctx, ctx.getString(R.string.browser_private_login), touchToTakeover = false)
        } catch (e: Exception) {
            handoff.record(Stage.CANCELLED)
            throw e
        }
        JSONObject().put("handoffToken", token).put("statusTool", "browser_handoff_status")
            .put("state", "requested").put("authenticationVerified", false)
    }

    fun protectedLoginStatus(caller: String, token: String, after: Int): JSONObject? =
        onMain { handoff.status(caller, token, after) }

    @Volatile private var protectedUiActive = false

    internal fun privateLoginActive(): Boolean = protectedUiActive

    internal fun browserVisible() = onMain { handoff.record(Stage.VISIBLE) }
    internal fun browserOwnerInteracting() = onMain { handoff.record(Stage.OWNER_INTERACTING) }

    /** Pop the browser to the foreground for a login / captcha / SMS step the owner does himself. */
    fun needHuman(ctx: Context, reason: String, touchToTakeover: Boolean = false): String = onMain {
        check(humanReason == null) { "이미 사용자가 브라우저를 조작 중이에요." }
        openDefaultIfUnused(ctx)
        val label = reason.take(160).ifBlank { "직접 조작" }
        if (!touchToTakeover) takeOver(label, explicit = true)
        try {
            val intent = Intent(ctx, BrowserActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("reason", label)
                .putExtra("touchToTakeover", touchToTakeover)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            humanDone(notify = false)
            throw e
        }
        if (touchToTakeover) "브라우저 열기를 요청했어요. 페이지를 터치하면 직접 조작할 수 있어요."
        else "직접 조작을 요청했어요. 완료를 누르면 앱봇이 이어서 조작해요."
    }

    internal fun takeOver(reason: String, explicit: Boolean = false) = onMain {
        if (ownership.takeOver(reason, explicit)) updateDebugging()
    }

    /** Called for a real activity focus transition, not IME or window-overlay focus. */
    internal fun appLostFocus(activity: android.app.Activity) = onMain {
        if (activity.isChangingConfigurations) return@onMain
        val power = activity.getSystemService(android.os.PowerManager::class.java)
        val keyguard = activity.getSystemService(android.app.KeyguardManager::class.java)
        if (power?.isInteractive != true || keyguard?.isKeyguardLocked != false) return@onMain
        if (BrowserOwnership.releaseTouchesOnAppSwitch(listOf(ownership) + extra.values.map { it.owner })) {
            updateDebugging()
        }
    }

    internal fun humanDoneFrom(page: WebView, ownerFinished: Boolean) = onMain {
        if (page === web) humanDone(completed = ownerFinished || !protectedUiActive)
    }

    fun humanDone(notify: Boolean = true, completed: Boolean = true) = onMain {
        if (protectedUiActive) {
            // End the DOM session before unlocking. Even Done might leave an OTP or
            // identifier in the form. The next request opens a clean view with its cookies.
            runCatching { CookieManager.getInstance().flush() }
            val old = web
            web = null
            hasRequestedNavigation = false
            loadLatch?.countDown()
            loadLatch = null
            loadError = null
            runCatching {
                (old?.parent as? android.view.ViewGroup)?.removeView(old)
                old?.setOnTouchListener(null)
                old?.destroy()
            }
            handoff.record(if (completed && notify) Stage.OWNER_RETURNED else Stage.CANCELLED)
            protectedUiActive = false
        }
        if (ownership.resumeAgent(notify && completed)) updateDebugging()
    }
}
