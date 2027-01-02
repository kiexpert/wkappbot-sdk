package kr.kivilab.appbot

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.RenderProcessGoneDetail
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject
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
    private val loads = mutableMapOf<WebView, PageLoad>() // the open each page is still working on. Main thread only.
    /** Android tells onPageStarted only once the server has answered; [asked] is when the page asked to move on. */
    private class NavTrack {
        var seq = 0; var active = false; var error: String? = null; var asked = 0L
        /** An asked-for page that never comes (a download, an empty answer) stops counting after [ASKED_MS]. */
        fun pending() = asked != 0L && System.nanoTime() - asked < TimeUnit.MILLISECONDS.toNanos(ASKED_MS)
    }
    private const val ASKED_MS = 8_000L
    private val navTracks = mutableMapOf<WebView, NavTrack>() // main-frame navigations. Main thread only.
    private fun nav(v: WebView): NavTrack = navTracks.getOrPut(v) { NavTrack() }
    private val ownership = BrowserOwnership()
    private data class Opened(val id: Int, val created: Boolean, val view: WebView, val load: PageLoad,
        val target: String, val mode: BrowserMode)
    private data class ExtraPage(var tab: ExtraTab, val view: WebView, val owner: BrowserOwnership, var lastUsed: Long,
        var usedAt: Long = SystemClock.elapsedRealtime(),
        var seen: Boolean = false) { // the owner has looked at it or held it: age never closes it // lastUsed orders recycling; usedAt gives the age
        fun touch() { usedAt = SystemClock.elapsedRealtime() }
    }
    private val extra = linkedMapOf<Int, ExtraPage>()
    private val _extraTabs = mutableStateListOf<ExtraTab>()
    internal val extraTabs: List<ExtraTab> get() = _extraTabs
    /** A "show this slot" request from a home activity card, the mini lens or a slot notification card; the home tab strip reads it and selects that tab. */
    internal val openSlotRequest = mutableStateOf<Int?>(null)
    /** Wall-clock time (epoch ms) each browser slot was last used, for the home activity cards. Main thread only. */
    private val slotUsedAtMs = mutableMapOf<Int, Long>()
    private var openSlotEpoch: String? = null
    private var tabClock = 0L
    private var visibleExtra: Int? = null
    private val sdkStatus = mutableStateOf<TabStatus?>(null) // slot 1; null until something was asked of it
    private val sdkHeld = mutableStateOf(false)
    /** Application context for the slot notification cards; set by [view] and [openCdp] (main thread). */
    private var appCtx: Context? = null
    internal val sdkTabStatus: TabStatus? get() = if (sdkHeld.value) TabStatus.HELD else sdkStatus.value
    private const val PASSWORD_PROBE = "!!document.querySelector('input[type=password]')"
    private val gone = mutableSetOf<Int>() // slots whose page process died and were not opened again. Main thread only.
    private val pending = PageWaiters<WebView>() // evals still waiting on a page. Main thread only.
    private val thrown = mutableMapOf<WebView, String>() // what the last injected script threw, until its answer. Main thread only.
    private val _sdkGeneration = mutableIntStateOf(0)
    /** Changes when slot 1's WebView was thrown away, so a screen showing it mounts the new one. */
    internal val sdkGeneration: Int get() = _sdkGeneration.intValue
    /** Set by the full-screen browser while it shows slot 1. Main thread only. */
    internal var onSdkPageGone: (() -> Unit)? = null
    private val evals = java.util.concurrent.atomic.AtomicInteger()
    private const val PROMISE_MS = 10_000L
    private const val PAGE_DIED = "the page process died; open the page again"
    val humanReason: String? get() = ownership.ownerReason

    private var madeAt = 0L // when slot 1's view was made, for the record of a stuck open
    private const val SDK_HOME = "https://kiexpert.github.io/wkappbot-sdk/"
    private const val W = 1080
    private const val H = 1920

    // ---- Desktop mode (default on) and the http -> https upgrade -------------------------------------------------
    private const val MODE_PREFS = "browser_mode"
    private const val KEY_DESKTOP_DEFAULT = "desktop"
    /** Explicit per-slot mode chosen by browser_open mode or cdp open --mode; a slot absent here uses the default. Main thread only. */
    private val slotModes = mutableMapOf<Int, BrowserMode>()
    /** Per-WebView http -> https upgrade loop guard. Main thread only. */
    private val httpsGuards = mutableMapOf<WebView, HttpsUpgradeGuard>()

    /** The default for slots without an explicit choice: desktop Chrome User-Agent unless the owner turned it off. */
    internal fun isDesktopDefault(ctx: Context): Boolean = runCatching {
        ctx.applicationContext.getSharedPreferences(MODE_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DESKTOP_DEFAULT, true)
    }.getOrDefault(true)

    /** `app_settings_set {"setting":"browser_desktop","enabled":...}`: stores the default and applies it to live tabs. */
    internal fun setDesktopDefault(ctx: Context, enabled: Boolean) {
        runCatching {
            ctx.applicationContext.getSharedPreferences(MODE_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_DESKTOP_DEFAULT, enabled).apply()
        }
        refreshModes(ctx)
    }

    internal fun defaultMode(ctx: Context): BrowserMode = if (isDesktopDefault(ctx)) BrowserMode.DESKTOP else BrowserMode.MOBILE

    /** The mode [slot] uses: its explicit choice, else the default. */
    internal fun modeOf(ctx: Context, slot: Int): BrowserMode = slotModes[slot] ?: defaultMode(ctx)

    /** Sets a slot's mode (null = back to the default) and applies it to the slot's live WebView for its next load. */
    internal fun setMode(ctx: Context, slot: Int, mode: BrowserMode?) = onMain {
        if (mode == null) slotModes.remove(slot) else slotModes[slot] = mode
        val v = if (slot == 1) web else extra[slot]?.view
        if (v != null) applyMode(ctx, v, modeOf(ctx, slot))
    }

    /**
     * Re-applies the default to every live WebView and drops per-slot choices, so the global switch always takes
     * effect. A per-slot mode set by browser_open / cdp open --mode holds until the switch changes or the tab closes.
     */
    internal fun refreshModes(ctx: Context) = onMain {
        slotModes.clear()
        val mode = defaultMode(ctx)
        web?.let { applyMode(ctx, it, mode) }
        extra.values.forEach { p -> applyMode(ctx, p.view, mode) }
    }

    /**
     * Applies [mode] to [v]'s WebView settings: the desktop Chrome User-Agent and wide viewport, or the WebView's
     * own Android User-Agent and default viewport. JavaScript, DOM storage, cookies, file access and the secure
     * flags are not touched here.
     */
    private fun applyMode(ctx: Context, v: WebView, mode: BrowserMode) {
        val defaultUa = runCatching { WebSettings.getDefaultUserAgent(ctx.applicationContext) }.getOrNull()
            ?: v.settings.userAgentString
        v.settings.userAgentString = BrowserUserAgent.forMode(mode, defaultUa)
        v.settings.useWideViewPort = BrowserUserAgent.useWideViewport(mode)
        v.settings.loadWithOverviewMode = BrowserUserAgent.loadWithOverviewMode(mode)
    }

    private fun httpsGuard(v: WebView): HttpsUpgradeGuard = httpsGuards.getOrPut(v) { HttpsUpgradeGuard() }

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
        appCtx = ctx.applicationContext
        web?.let { return it }
        updateDebugging()
        val w = WebView(ctx.applicationContext)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true // persistent logins (localStorage) + cookies
        applyMode(ctx, w, modeOf(ctx, 1))
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        watchErrors(w)
        w.webViewClient = client()
        w.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, W, H)
        web = w
        madeAt = SystemClock.elapsedRealtime()
        return w
    }

    /**
     * The renderer of [v] died (crash, or the system took its memory back). Unhandled, Android ends the whole app, so the
     * dead view is thrown away, whoever was waiting on it is told, and the next open makes a new one.
     */
    private fun pageGone(v: WebView): Boolean {
        val tabId = extra.values.firstOrNull { it.view === v }?.tab?.id
        pending.release(v)
        thrown.remove(v)
        if (tabId != null) {
            gone.add(tabId)
            closeExtraTab(tabId)
            return true
        }
        loads.remove(v)?.drop(PAGE_DIED)
        navTracks.remove(v)
        if (web !== v) return true // already thrown away
        gone.add(1)
        httpsGuards.remove(v)
        web = null
        BrowserLens.onTabClosed(1)
        hasRequestedNavigation = false
        ownership.resumeAgent()
        sdkStatus.value = TabStatus.FAILED
        notifySlot(v, 1, TabStatus.FAILED)
        _sdkGeneration.intValue++
        updateDebugging()
        onSdkPageGone?.invoke()
        (v.parent as? android.view.ViewGroup)?.removeView(v)
        v.setOnTouchListener(null)
        v.destroy()
        return true
    }

    private fun client() = object : WebViewClient() { // Also keeps web navigation inside a detached tab.
        override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail) = pageGone(v)
        override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
            nav(v).asked = 0L
            loads[v]?.let { it.started = true; it.starts++; it.startedBy = PageLoad.kindOf(url, it.asked, SDK_HOME) }
            nav(v).let { it.seq += 1; it.active = true; it.error = null }
            setStatus(v, TabStatus.LOADING)
        }
        override fun onPageFinished(v: WebView, url: String) {
            nav(v).active = false
            if (nav(v).error == null) httpsGuards[v]?.onPageLanded() // a clean page ends the upgrade chain
            CookieManager.getInstance().flush()
            loads[v]?.finishCallback()
            settle(v)
        }
        override fun shouldOverrideUrlLoading(v: WebView, req: android.webkit.WebResourceRequest): Boolean {
            if (req.isForMainFrame) {
                nav(v).let { it.asked = System.nanoTime(); it.error = null }
                // Cleartext stays off: a plain-http main-frame GET navigation or redirect goes to https instead.
                val https = httpsGuard(v).decide(req.url?.toString(), mainFrame = true,
                    nowMs = SystemClock.elapsedRealtime(), method = req.method)
                if (https != null) {
                    v.loadUrl(https)
                    return true
                }
            }
            return false
        }
        override fun onReceivedError(v: WebView, req: android.webkit.WebResourceRequest, e: android.webkit.WebResourceError) {
            if (req.isForMainFrame) {
                nav(v).let { it.active = false; it.asked = 0L; it.error = "${e.errorCode} ${e.description}" }
                loads[v]?.let { it.error = "${e.errorCode} ${e.description}"; it.done.countDown() }
                setStatus(v, TabStatus.FAILED)
            }
        }
        override fun onReceivedHttpError(v: WebView, req: android.webkit.WebResourceRequest, r: android.webkit.WebResourceResponse) {
            if (req.isForMainFrame) loads[v]?.httpStatus = r.statusCode
        }
    }

    /** Main thread only. An open still waiting on this page is told that it will not get its answer. */
    private fun begin(v: WebView, url: String): PageLoad {
        loads.remove(v)?.drop("another call opened a different page in this tab")
        nav(v).let { it.active = false; it.asked = 0L } // onPageStarted of this load turns it on again
        val load = PageLoad(PageLoad.isJump(v.url, url), url)
        loads[v] = load
        setStatus(v, TabStatus.LOADING, url)
        v.loadUrl(url)
        return load
    }

    /** Main thread only. */
    private fun setStatus(v: WebView, s: TabStatus, urlOverride: String? = null) {
        if (v === web) { sdkStatus.value = s; notifySlot(v, 1, s, urlOverride) }
        else extra.values.firstOrNull { it.view === v }?.let { publish(it, it.tab.copy(status = s)); notifySlot(v, it.tab.id, s, urlOverride) }
    }

    /**
     * Tells the slot's notification card what the page is doing. The card is built from the cleaned
     * domain/title only; the SDK tab's own home page is not browser work and stays out of the shade.
     */
    private fun notifySlot(v: WebView, slot: Int, status: TabStatus, urlOverride: String? = null) {
        val ctx = appCtx ?: return
        val url = urlOverride ?: v.url
        if (slot == 1 && url.orEmpty().startsWith(SDK_HOME)) {
            BrowserSlotNotifications.closed(ctx, 1)
            return
        }
        BrowserSlotNotifications.update(ctx, slot, url, if (urlOverride == null) v.title else null, extra[slot]?.tab?.label, status)
    }

    /** Main thread only. The only writer of the tab list after a tab was added. */
    private fun publish(page: ExtraPage, tab: ExtraTab) {
        page.tab = tab
        val at = _extraTabs.indexOfFirst { it.id == tab.id }
        if (at >= 0 && _extraTabs[at] != tab) _extraTabs[at] = tab
    }

    /** A main-frame load ended: read what it ended as, asking the page whether it wants a password. */
    private fun settle(v: WebView) {
        val seq = nav(v).seq
        val error = nav(v).error
        val http = loads[v]?.httpStatus ?: 0
        v.evaluateJavascript(PASSWORD_PROBE) {
            if (navTracks[v]?.let { n -> n.seq == seq && !n.active } == true) setStatus(v, TabStatus.landed(v.url.orEmpty(), error, http, it == "true"))
        }
        val slot = slotOf(v)
        // Only a page the agent opened keeps the slot active; a page the owner loads in the app does not.
        if (loads[v] != null) BrowserLens.onSlotWork(slot)
        BrowserLens.requestRefresh(v.context, v, slot)
    }

    /** The mini lens slot for this WebView: 1 = the SDK tab, else the numbered tab's id. */
    private fun slotOf(v: WebView): Int =
        if (v === web) 1 else extra.values.firstOrNull { it.view === v }?.tab?.id ?: 1

    /**
     * Close finished tabs nobody has used for [TabAging.MAX_IDLE_MS], except [keep]. The page is asked again first: a
     * sign-in form can appear without a load, and that tab is waiting for the owner.
     */
    internal fun closeAgedTabs(keep: Int? = null) = onMain {
        fun expired(p: ExtraPage) = p.tab.id != keep && TabAging.expired(TabAging.Tab(p.tab.id, p.tab.status,
            SystemClock.elapsedRealtime() - p.usedAt, p.owner.ownerReason != null, visibleExtra == p.tab.id,
            nav(p.view).active || nav(p.view).pending() || pending.waiting(p.view), p.view.url.orEmpty(), p.seen))
        extra.values.filter(::expired).forEach { page ->
            page.view.evaluateJavascript(TabProbe.SCRIPT) {
                if (extra[page.tab.id] !== page) return@evaluateJavascript
                when (TabProbe.verdict(it)) {
                    TabProbe.Verdict.LOGIN -> { publish(page, page.tab.copy(status = TabStatus.LOGIN)); notifySlot(page.view, page.tab.id, TabStatus.LOGIN) }
                    TabProbe.Verdict.CLOSE -> if (expired(page)) closeExtraTab(page.tab.id)
                    TabProbe.Verdict.KEEP -> {}
                }
            }
        }
    }

    /**
     * evaluateJavascript answers "null" for a script that threw and does not say what it threw: the words are read from
     * the page's console, where an injected script goes under no name or the page's own address. Whether our script
     * failed is not decided here (the page's own errors look the same); see [eval]. Dialogs stay suppressed, as they are
     * on a WebView without this client.
     */
    private fun watchErrors(w: WebView) {
        w.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR && m.message().startsWith("Uncaught")) {
                    val from = m.sourceId().orEmpty()
                    if (from.isEmpty() || from == w.url) thrown[w] = m.message().take(500)
                }
                return false
            }
            override fun onJsAlert(v: WebView, url: String, message: String, r: JsResult) = true.also { r.cancel() }
            override fun onJsConfirm(v: WebView, url: String, message: String, r: JsResult) = true.also { r.cancel() }
            override fun onJsPrompt(v: WebView, url: String, message: String, def: String?, r: JsPromptResult) = true.also { r.cancel() }
            override fun onJsBeforeUnload(v: WebView, url: String, message: String, r: JsResult) = true.also { r.confirm() }
        }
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
            gone.remove(1)
        }
    }

    internal fun release() { onMain { CookieManager.getInstance().flush() } }

    private fun requireAgentControl() {
        check(humanReason == null) { "사용자가 브라우저를 조작 중이에요." }
    }

    private fun updateDebugging() { // called after every ownership change, so the tabs' holder is refreshed here too
        val sdkWasHeld = sdkHeld.value
        sdkHeld.value = humanReason != null
        if (sdkWasHeld != sdkHeld.value && sdkStatus.value != null) {
            web?.let { notifySlot(it, 1, if (sdkHeld.value) TabStatus.HELD else sdkStatus.value ?: TabStatus.LOADING) }
        }
        extra.values.forEach {
            val held = it.owner.ownerReason != null
            if (held) it.seen = true
            if (held != it.tab.held) { it.touch(); publish(it, it.tab.copy(held = held)); notifySlot(it.view, it.tab.id, if (held) TabStatus.HELD else it.tab.status) }
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG && humanReason == null && extra.values.none { it.owner.ownerReason != null })
    }

    /** The page and input owner behind a slot: 1 = the SDK tab, 2..9 = the numbered tabs of `cdp open --tab N`. Main thread only. */
    private fun target(ctx: Context, slot: Int, dataOnly: Boolean): Pair<WebView, BrowserOwnership> {
        // A page process that died says so on every slot (cdp eval --tab N and browser_snapshot both report it).
        check(slot !in gone) { PAGE_DIED }
        // A numbered slot that was never opened or was closed (also between a tool's check and this call) is slot_not_open.
        val (v, o) = if (slot == 1) view(ctx) to ownership
            else extra[slot]?.let { it.view to it.owner } ?: error(BrowserSlotArgs.notOpen(slot))
        check(o.ownerReason == null) { "사용자가 브라우저를 조작 중이에요." }
        extra[slot]?.let { it.lastUsed = ++tabClock; it.touch() } // a tab being worked in is not the one to recycle
        // The CDP seam reaches only a data:text/html page (opaque origin): it never runs script in a logged-in site.
        if (dataOnly) check(CdpAdapter.isDataPage(v.url)) { "the cdp seam serves data:text/html pages only (slot $slot is not one)" }
        return v to o
    }

    private fun evalRaw(ctx: Context, js: String, timeoutMs: Long = 15_000, slot: Int = 1, dataOnly: Boolean = false,
                        said: AtomicReference<String>? = null): String {
        val res = AtomicReference<String>(); val done = CountDownLatch(1)
        var page: WebView? = null
        onMain {
            val (v, o) = target(ctx, slot, dataOnly)
            BrowserLens.onSlotWork(slot)
            val epoch = o.epoch
            page = v
            if (!pending.waiting(v)) thrown.remove(v) // left from before this call
            pending.add(v, done)
            v.evaluateJavascript(js) { value ->
                thrown.remove(v)?.let { said?.set(it) }
                if (o.accepts(epoch)) res.set(value)
                done.countDown()
            }
        }
        val answered = done.await(timeoutMs, TimeUnit.MILLISECONDS)
        onMain { page?.let { pending.done(it, done) } }
        if (!answered) throw IllegalStateException("eval timed out")
        if (res.get() == null) onMain {
            check(slot !in gone) { PAGE_DIED }
            check(slot == 1 || extra[slot]?.view === page) { "the tab was closed" }
        }
        val answer = res.get() ?: throw IllegalStateException("브라우저 조작이 중단됐어요.")
        page?.let { BrowserLens.requestRefresh(ctx, it, slot) }
        return answer
    }

    private data class PageState(val seq: Int, val active: Boolean, val pending: Boolean, val url: String, val title: String,
        val error: String?)

    private fun pageState(v: WebView): PageState =
        PageState(nav(v).seq, nav(v).active, nav(v).pending(), v.url.orEmpty(), v.title.orEmpty(), nav(v).error)

    /** How many main-frame navigations the slot's page has started so far. */
    internal fun navSeq(ctx: Context, slot: Int = 1): Int = onMain { pageState(target(ctx, slot, false).first).seq }

    /**
     * Wait for a navigation an action may have started: up to [graceMs] for a main-frame navigation to begin on
     * [slot], then (when one began after [seqBefore]) until onPageFinished or an error, at most [timeoutMs].
     * The answer names the page as it is now and whether a navigation happened; a page does not report its own
     * navigation before the click that starts it has returned, which is the grace wait's job.
     */
    internal fun afterAction(ctx: Context, slot: Int = 1, seqBefore: Int, graceMs: Long = 300, timeoutMs: Long = 12_000): JSONObject {
        val start = System.nanoTime()
        val graceEnd = start + TimeUnit.MILLISECONDS.toNanos(graceMs)
        val hardEnd = start + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var state = onMain { pageState(target(ctx, slot, false).first) }
        while (state.seq == seqBefore && !state.active && !state.pending && System.nanoTime() < graceEnd) {
            Thread.sleep(25)
            state = onMain { pageState(target(ctx, slot, false).first) }
        }
        val asked = state.pending
        while ((state.active || state.pending) && System.nanoTime() < hardEnd) {
            Thread.sleep(25)
            state = onMain { pageState(target(ctx, slot, false).first) }
        }
        val navigated = state.seq != seqBefore || state.active || state.pending || (asked && state.error != null)
        return JSONObject().put("navigated", navigated).put("finished", !state.active && !state.pending)
            .put("url", state.url).put("title", state.title)
            .also { if (state.error != null && navigated) it.put("error", state.error) }
    }

    /** Wait for a main-frame navigation already in flight (not for one to begin). */
    internal fun waitIdle(ctx: Context, slot: Int = 1, timeoutMs: Long = 12_000): JSONObject =
        afterAction(ctx, slot, navSeq(ctx, slot), graceMs = 0, timeoutMs = timeoutMs)

    /** Slots with a live page, for `cdp ports`: (slot, current url or null). */
    internal fun slotPages(ctx: Context): List<Pair<Int, String?>> = onMain {
        listOf(1 to web?.url) + extra.values.map { it.tab.id to it.view.url }
    }

    /** True when [slot] has a live page: slot 1 is created on demand, 2..9 only after browser_open or cdp open. */
    internal fun slotOpen(slot: Int): Boolean = onMain {
        if (slot == 1) 1 !in gone else extra[slot] != null && slot !in gone
    }

    internal fun openCdp(ctx: Context, route: BrowserOpenRoute, controlReturn: ((Int) -> Unit)? = null): JSONObject {
        appCtx = ctx.applicationContext
        if (route.slot == 1) return open(ctx, route.url, controlReturn, route.mode).put("tabId", "sdk").put("slot", 1).put("created", false)
        closeAgedTabs(keep = route.slot)
        val opened = onMain {
            val id = BrowserTabSlots.select(route.slot, extra.values.map {
                BrowserTabSlots.Slot(it.tab.id, it.lastUsed, visibleExtra == it.tab.id, it.owner.ownerReason != null)
            }) ?: error(BrowserTabSlots.refusal(route.slot))
            val tab = ExtraTab(id, if (CdpAdapter.isDataPage(route.url)) "data page" else java.net.URI(route.url).host.take(45))
            gone.remove(id)
            BrowserLens.onSlotWork(id)
            if (route.mode != null) slotModes[id] = route.mode
            val now = SystemClock.elapsedRealtime()
            val current = extra[id]
            if (current != null) {
                BrowserSlotNotifications.closed(ctx, id) // old card actions cannot target the replacement
                applyMode(ctx, current.view, modeOf(ctx, id))
                val guard = httpsGuard(current.view)
                guard.reset() // an explicit cdp open is a fresh navigation
                val target = guard.decide(route.url, mainFrame = true, nowMs = now) ?: route.url
                val load = begin(current.view, target)
                current.owner.bindControlReturn(controlReturn?.let { callback -> { callback(id) } })
                current.lastUsed = ++tabClock
                current.touch()
                noteSlotUse(id)
                current.seen = visibleExtra == id // a new address from the agent: unseen again, unless it is on screen
                publish(current, tab.copy(held = current.tab.held))
                BrowserSlotNotifications.update(ctx, id, route.url, null, tab.label, TabStatus.LOADING)
                return@onMain Opened(id, false, current.view, load, target, modeOf(ctx, id))
            }
            val page = WebView(ctx.applicationContext)
            page.settings.javaScriptEnabled = true
            page.settings.domStorageEnabled = true
            page.settings.allowFileAccess = false
            page.settings.allowContentAccess = false
            watchErrors(page)
            page.webViewClient = client()
            applyMode(ctx, page, modeOf(ctx, id))
            val guard = httpsGuard(page)
            guard.reset() // an explicit cdp open is a fresh navigation
            val target = guard.decide(route.url, mainFrame = true, nowMs = now) ?: route.url
            val load = try {
                page.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
                page.layout(0, 0, W, H)
                begin(page, target)
            } catch (e: Exception) {
                page.destroy()
                throw e
            }
            val tabOwnership = BrowserOwnership().apply { bindControlReturn(controlReturn?.let { callback -> { callback(id) } }) }
            extra[id] = ExtraPage(tab, page, tabOwnership, ++tabClock)
            noteSlotUse(id)
            val insertion = _extraTabs.indexOfFirst { it.id > id }
            if (insertion < 0) _extraTabs.add(tab) else _extraTabs.add(insertion, tab)
            BrowserSlotNotifications.update(ctx, id, route.url, null, tab.label, TabStatus.LOADING)
            Opened(id, true, page, load, target, modeOf(ctx, id))
        }
        val (id, created, view, load, target, mode) = opened
        val finished = load.done.await(45, TimeUnit.SECONDS)
        return onMain {
            loads.remove(view, load)
            val r = JSONObject().put("tabId", "web-$id").put("slot", id).put("created", created)
                .put("finished", finished && !load.dropped).put("mode", mode.id)
            if (target != route.url) r.put("upgradedTo", target)
            val failed = load.error
            if (failed != null) r.put("error", failed)
            else {
                if (load.httpStatus > 0) r.put("status", load.httpStatus)
                PageLoad.redirectedTo(target, view.url)?.let { r.put("redirectedTo", it) }
                r.put("title", view.title.orEmpty())
            }
            r
        }
    }

    /** Ask the home tab strip to show [slot] in front (2..9 = numbered tabs, 1 = the SDK tab). */
    internal fun requestOpenSlot(slot: Int, epoch: String? = null) = onMain {
        if (BrowserSlotNotificationCore.validSlot(slot)) {
            openSlotEpoch = epoch
            openSlotRequest.value = slot
        }
    }

    /** Drop a pending lens request (the tab closed, the launch failed, or the owner must stay on consent). */
    internal fun clearOpenSlotRequest(slot: Int? = null) = onMain {
        if (slot == null || openSlotRequest.value == slot) {
            openSlotRequest.value = null
            openSlotEpoch = null
        }
    }

    internal fun consumeOpenSlot(slot: Int): Boolean = onMain {
        if (openSlotRequest.value != slot) return@onMain false
        val epoch = openSlotEpoch
        openSlotRequest.value = null
        openSlotEpoch = null
        (epoch == null || BrowserSlotNotifications.isCurrent(slot, epoch)) && (slot == 1 || slot in extra)
    }

    /** Marks [slot] as just used by the owner (a tab strip tap), so the home activity cards put it first. */
    internal fun markSlotUsed(slot: Int) = onMain {
        if (slot in ActivityCardCore.MIN_SLOT..ActivityCardCore.MAX_SLOT && (slot == 1 || extra.containsKey(slot))) noteSlotUse(slot)
    }

    /** Main thread only. */
    private fun noteSlotUse(slot: Int) { slotUsedAtMs[slot] = System.currentTimeMillis() }

    /**
     * Home activity cards: the live browser slots (1 = the SDK tab, 2..9 = numbered tabs) with
     * their status and the time they were last used. Only the slot number, its host label and
     * status leave here; never a URL, query or page text.
     */
    internal fun activitySlots(): List<ActivityCardCore.Slot> = onMain {
        val out = ArrayList<ActivityCardCore.Slot>()
        sdkTabStatus?.let { status -> slotUsedAtMs[1]?.let { at -> out.add(ActivityCardCore.Slot(1, "SDK", status, at)) } }
        for (page in extra.values) {
            val at = slotUsedAtMs[page.tab.id] ?: continue
            out.add(ActivityCardCore.Slot(page.tab.id, page.tab.label, page.tab.shown, at))
        }
        out
    }

    internal fun selectExtraTab(id: Int) = onMain {
        extra[id]?.let {
            if (visibleExtra != id) it.lastUsed = ++tabClock
            it.touch()
            it.seen = true
            visibleExtra = id
            noteSlotUse(id)
        }
    }
    internal fun extraTabView(id: Int): WebView? = onMain {
        extra[id]?.let {
            if (visibleExtra != id) it.lastUsed = ++tabClock
            it.touch()
            it.seen = true
            visibleExtra = id
            it.view
        }
    }
    internal fun hideExtraTab(id: Int) = onMain {
        if (visibleExtra == id) { visibleExtra = null; extra[id]?.touch() } // age counts from when the owner looked away
    }
    internal fun takeExtraTab(id: Int) = onMain {
        if (extra[id]?.owner?.takeOver("직접 조작") == true) updateDebugging()
    }
    internal fun resumeExtraTab(id: Int) = onMain {
        if (extra[id]?.owner?.resumeAgent() == true) updateDebugging()
    }
    /** `cdp close`: a numbered tab only, and never one the owner is using or looking at. */
    internal fun agentClose(slot: Int) = onMain {
        check(slot != 1) { "the SDK tab is never closed" }
        val page = extra[slot] ?: error("no browser tab in slot $slot")
        check(page.owner.ownerReason == null && visibleExtra != slot) { BrowserTabSlots.refusal(slot) }
        closeExtraTab(slot)
    }

    internal fun closeExtraTab(id: Int) = onMain {
        if (visibleExtra == id) visibleExtra = null
        if (openSlotRequest.value == id) {
            openSlotRequest.value = null
            openSlotEpoch = null
        }
        val page = extra.remove(id)
        if (page != null) {
            pending.release(page.view)
            loads.remove(page.view)?.drop("the tab was closed")
            navTracks.remove(page.view)
            httpsGuards.remove(page.view)
            slotModes.remove(id)
            thrown.remove(page.view)
            (page.view.parent as? android.view.ViewGroup)?.removeView(page.view)
            page.view.setOnTouchListener(null)
            page.view.destroy()
            _extraTabs.removeAll { it.id == id }
            slotUsedAtMs.remove(id)
            BrowserLens.onTabClosed(id)
            appCtx?.let { BrowserSlotNotifications.closed(it, id) }
            updateDebugging()
        }
    }

    /** The notification card's close action: closes one numbered tab. The SDK tab (slot 1) is never closed. */
    internal fun closeSlot(slot: Int) = onMain { if (slot != 1) closeExtraTab(slot) }

    /** Re-posts a card for every live slot (notifications switched back on after an opt-out). */
    internal fun resyncSlotNotifications() = onMain {
        if (appCtx == null) return@onMain
        web?.let { notifySlot(it, 1, if (sdkHeld.value) TabStatus.HELD else sdkStatus.value ?: return@let) }
        extra.values.forEach { notifySlot(it.view, it.tab.id, if (it.tab.held) TabStatus.HELD else it.tab.status) }
    }

    /**
     * browser_open on a named slot. Slot 1 is the SDK tab and takes [open] unchanged; 2..9 opens that numbered tab,
     * reusing it when it is already there ([openCdp]), with the same URL rules as `cdp open` and the same [mode]
     * option (null keeps the tab's current mode). A slot the owner is using is refused by [BrowserTabSlots]; this
     * never falls back to slot 1. browser_open answers an http -> https upgrade as `upgradedFrom` on every slot.
     */
    fun openSlot(ctx: Context, url: String, slot: Int, controlReturn: ((Int) -> Unit)? = null, mode: BrowserMode? = null): JSONObject {
        require(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("data:text/html")) { "url must be http(s) or data:text/html" }
        if (slot == 1) return open(ctx, url, controlReturn, mode)
        val checked = BrowserOpenRoute.checkedUrl(url) ?: error("url must be http(s) or data:text/html")
        return BrowserSlotArgs.upgradedFrom(checked, openCdp(ctx, BrowserOpenRoute(checked, slot, mode), controlReturn))
    }

    /**
     * Load [url], wait for the main-frame load, and report status / title / chat textarea. [mode] sets this tab's
     * browser mode (desktop default / mobile); null keeps the slot's current choice. A public http:// URL is
     * upgraded to https:// (cleartext stays off) and answered with `upgradedFrom`.
     */
    fun open(ctx: Context, url: String, controlReturn: ((Int) -> Unit)? = null, mode: BrowserMode? = null): JSONObject {
        require(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("data:text/html")) { "url must be http(s) or data:text/html" }
        var target = url
        val (page, load) = onMain {
            requireAgentControl()
            gone.remove(1)
            val v = view(ctx)
            BrowserSlotNotifications.closed(ctx, 1)
            if (mode != null) slotModes[1] = mode
            applyMode(ctx, v, modeOf(ctx, 1))
            noteSlotUse(1)
            BrowserLens.onSlotWork(1)
            val guard = httpsGuard(v)
            guard.reset() // an explicit open is a fresh navigation
            val next = guard.decide(url, mainFrame = true, nowMs = SystemClock.elapsedRealtime()) ?: url
            target = next
            val load = begin(v, next)
            ownership.bindControlReturn(controlReturn?.let { callback -> { callback(1) } })
            hasRequestedNavigation = true
            v to load
        }
        val lender = Lender(ctx, page, load)
        val waited = StallWait.wait(target.startsWith("data:"), lender, SystemClock::elapsedRealtime)
        if (BuildConfig.DEBUG && waited.lent) lender.record(waited)
        val finished = waited.finished
        if (BuildConfig.DEBUG && !finished) logUnfinished(ctx, page, load)
        val landed = onMain {
            val current = loads[page] === load
            if (BuildConfig.DEBUG && (!finished || load.dropped)) {
                android.util.Log.d("AppBotBrowserProof", "open_wait finished=$finished started=${load.started} " +
                    "jump=${load.jump} ignoredFinishes=${load.ignoredFinishCallbacks} dropped=${load.dropped} " +
                    "current=$current errorPresent=${load.error != null}")
            }
            loads.remove(page, load)
            if (load.dropped) null else page.url
        }
        val r = JSONObject().put("url", target).put("finished", finished && !load.dropped)
            .put("mode", onMain { modeOf(ctx, 1).id })
        if (target != url) r.put("upgradedFrom", url)
        if (waited.lent) r.put("lent", true)
        // The load is not stopped: the page can still arrive after this answer.
        if (waited.stuck) r.put("stuck", true).put("stillLoading", true).put("progress", waited.progress)
        load.error?.let { return r.put("error", it) }
        PageLoad.redirectedTo(target, landed)?.let { r.put("redirectedTo", it) }
        // Navigation Timing L2 carries the main document's HTTP status (Chromium 109+).
        r.put("status", evalRaw(ctx, "(performance.getEntriesByType('navigation')[0]||{}).responseStatus||0").toIntOrNull() ?: 0)
        r.put("title", JSONObject("{\"t\":${evalRaw(ctx, "document.title")}}").optString("t"))
        r.put("hasTextarea", evalRaw(ctx, "!!document.querySelector('textarea')") == "true")
        return r
    }

    /** [StallWait]'s hands on the real view. A view on a screen or held by the owner is never moved. */
    private class Lender(private val ctx: Context, private val page: WebView, private val load: PageLoad) : StallWait.Page {
        private var back: BrowserShot.Loan? = null
        private var before = ""
        private var after = ""

        override fun awaitDone(ms: Long) = load.done.await(ms, TimeUnit.MILLISECONDS)
        override fun look() = onMain { page.progress to page.isAttachedToWindow }
        override fun lend(): Boolean {
            if (BuildConfig.DEBUG) logUnfinished(ctx, page, load)
            return onMain {
                if (humanReason != null || loads[page] !== load || page.isAttachedToWindow) false
                else {
                    before = sight()
                    back = runCatching { BrowserShot.hold(ctx.applicationContext, page) }.getOrNull()
                    back != null
                }
            }
        }
        override fun stillLent() = onMain { back?.held == true }
        override fun giveBack() {
            val give = back ?: return
            back = null
            onMain {
                after = sight()
                runCatching { give.giveBack() }
            }
        }
        private fun sight() = "windowVisibility=${page.windowVisibility} hasFocus=${page.hasWindowFocus()}"

        /** Which step helped, in numbers and fixed words only. */
        fun record(got: StallWait.Outcome) {
            val screenOn = ctx.getSystemService(android.os.PowerManager::class.java).isInteractive
            val (priority, waived) = onMain { page.rendererRequestedPriority to page.rendererPriorityWaivedWhenNotVisible }
            android.util.Log.d("AppBotBrowserProof", "open_lend finished=${got.finished} movedMs=${got.movedMs} " +
                "finishedMs=${got.finishedMs} before $before after $after priority=$priority waived=$waived screenOn=$screenOn")
        }
    }

    /** Debug builds: which document the view holds when an open never finished, in fixed words and numbers only. */
    private fun logUnfinished(ctx: Context, page: WebView, load: PageLoad) {
        val (view, progress) = onMain { PageLoad.kindOf(page.url, load.asked, SDK_HOME) to page.progress }
        val state = runCatching { evalRaw(ctx, "document.readyState+':'+document.title.length", 5_000).trim('"') }.getOrDefault("")
        val ready = state.substringBefore(':').takeIf { it == "loading" || it == "interactive" || it == "complete" } ?: "unknown"
        android.util.Log.d("AppBotBrowserProof", "open_doc view=$view progress=$progress ready=$ready " +
            "titleLen=${state.substringAfter(':', "").toIntOrNull() ?: -1} startedBy=${load.startedBy} starts=${load.starts} " +
            "attached=${onMain { page.isAttachedToWindow }} shown=${onMain { page.isShown }} " + ages(ctx))
    }

    /** Free memory, and how old the page view and the app process are, in numbers only. */
    private fun ages(ctx: Context): String {
        val memory = android.app.ActivityManager.MemoryInfo()
        ctx.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
        val at = SystemClock.elapsedRealtime()
        return "freeMb=${memory.availMem / 1_048_576} viewAgeS=${(at - madeAt) / 1000} " +
            "appAgeS=${(at - android.os.Process.getStartElapsedRealtime()) / 1000}"
    }

    /**
     * The value of [js], or a failure when it threw. A script that threw and one that answers null look alike, so a
     * `var` is put after it: it runs only if the script got to its end, and as a statement without a value it changes
     * neither the answer nor what the script leaves behind. The mark on the document keeps a script that navigated
     * away from counting as failed. A script that is one expression and answers a promise is answered with what the
     * promise settles to, waited for at most [PROMISE_MS].
     */
    fun eval(ctx: Context, js: String, slot: Int = 1, dataOnly: Boolean = false): String {
        val n = evals.incrementAndGet()
        val said = AtomicReference<String>()
        evalRaw(ctx, "window.__wkd$n=1", 15_000, slot, dataOnly)
        val expression = PageScripts.candidate(js)?.takeIf { evalRaw(ctx, PageScripts.probe(it, n), 15_000, slot, dataOnly) == "1" }
        val script = expression?.let { PageScripts.watched(it, n) } ?: js
        val answer = evalRaw(ctx, "$script\n;var __wkn$n=1;", 15_000, slot, dataOnly, said)
        if (answer == "null" && evalRaw(ctx, "window.__wkd$n===1&&window.__wkn$n!==1", 15_000, slot, dataOnly) == "true")
            error("the script failed: ${said.get() ?: "it threw"}")
        return if (answer == PageScripts.PROMISE) settled(ctx, n, slot, dataOnly) else answer
    }

    private fun settled(ctx: Context, n: Int, slot: Int, dataOnly: Boolean): String {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROMISE_MS)
        while (true) {
            when (evalRaw(ctx, PageScripts.state(n), 15_000, slot, dataOnly)) {
                "\"v\"" -> return evalRaw(ctx, PageScripts.value(n), 15_000, slot, dataOnly)
                "\"e\"" -> {
                    val why = org.json.JSONTokener(evalRaw(ctx, PageScripts.error(n), 15_000, slot, dataOnly)).nextValue()
                    error("the promise was rejected: $why")
                }
            }
            check(System.nanoTime() < end) { "the promise has not settled after ${PROMISE_MS / 1000} s" }
            Thread.sleep(100)
        }
    }

    private fun q(s: String) = JSONObject.quote(s)

    /** A click or type answers only when it happened; anything else is a refusal that says why. */
    private fun acted(answer: String, done: String): String = when (answer) {
        "\"$done\"" -> answer
        "\"no match\"" -> error("no element matches the selector")
        "\"bad selector\"" -> error("that is not a CSS selector")
        "\"not a text field\"" -> error("that element is not a text field")
        else -> error("the page did not do it")
    }

    private fun find(selector: String) =
        "var e;try{e=document.querySelector(${q(selector)})}catch(x){return 'bad selector'}if(!e)return 'no match';"

    /** True for a password, one-time code or card field, and when the page cannot be asked. */
    fun secretField(ctx: Context, selector: String, slot: Int = 1): Boolean = runCatching {
        evalRaw(ctx, "(function(){${find(selector)}var a=(e.getAttribute('autocomplete')||'').toLowerCase();" +
            "return e.type==='password'||/(current-password|new-password|one-time-code|(^| )cc-)/.test(a)?'secret':'plain'})()",
            5_000, slot) != "\"plain\""
    }.getOrDefault(true)

    /** What the element reads; null when the page cannot be asked. */
    fun labelOf(ctx: Context, selector: String, slot: Int = 1): String? {
        val said = evalRaw(ctx, "(function(){${find(selector)}return ((e.getAttribute('aria-label')||e.innerText||e.value||e.title||'')+" +
            "(e.type==='submit'?' submit':'')).slice(0,80)})()", 5_000, slot)
        return runCatching { org.json.JSONArray("[$said]").getString(0) }.getOrNull()?.takeIf { it != "no match" && it != "bad selector" }
    }

    /** Click via the DOM (works offscreen). */
    fun click(ctx: Context, selector: String, slot: Int = 1, dataOnly: Boolean = false): String = acted(
        evalRaw(ctx, "(function(){${find(selector)}e.click();return 'clicked'})()", 15_000, slot, dataOnly), "clicked")

    /** Type via the native value setter + input event so React-style editors see it. */
    fun type(ctx: Context, selector: String, text: String, slot: Int = 1, dataOnly: Boolean = false): String = acted(evalRaw(ctx, """(function(){
        ${find(selector)}
        if(!e.isContentEditable&&e.tagName!=='TEXTAREA'&&e.tagName!=='INPUT')return 'not a text field';
        e.focus();
        var p=e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
        if(e.isContentEditable){e.textContent=${q(text)}}
        else{Object.getOwnPropertyDescriptor(p,'value').set.call(e,${q(text)})}
        e.dispatchEvent(new Event('input',{bubbles:true}));return 'typed'})()""", 15_000, slot, dataOnly), "typed")

    /** Where the last screenshot came from: `frame`, `onscreen` or `fallback` (see [ShotFrames.Source]). */
    @Volatile internal var lastShotSource: String = ""

    /** PNG of the current page, base64, whether or not it is on screen (see [BrowserShot]). */
    fun screenshot(ctx: Context, slot: Int = 1, dataOnly: Boolean = false): String {
        val shot = BrowserShot.png(ctx, onMain { target(ctx, slot, dataOnly).first })
        lastShotSource = shot.source
        return shot.png
    }

    /** The screenshot, refused while a sensitive field is on the page. */
    fun guardedScreenshot(ctx: Context, slot: Int = 1): String {
        SensitivePage.refusal(runCatching { evalRaw(ctx, SensitivePage.PROBE, 5_000, slot) }.getOrNull())?.let { error(it) }
        return screenshot(ctx, slot)
    }

    /**
     * Pop the browser to the foreground for a login / captcha / SMS step the owner does himself. Slot 1 shows
     * [BrowserActivity] as before. Slot 2..9 takes over that numbered tab and brings the home tab strip to it
     * through [EXTRA_SLOT]; a slot with no live page is refused with slot_not_open, never slot 1.
     */
    fun needHuman(ctx: Context, reason: String, touchToTakeover: Boolean = false, slot: Int = 1): String {
        val asked = onMain {
            val label = reason.take(160).ifBlank { "직접 조작" }
            val handBack: () -> Unit
            if (slot == 1) {
                check(humanReason == null) { "이미 사용자가 브라우저를 조작 중이에요." }
                openDefaultIfUnused(ctx)
                if (!touchToTakeover) takeOver(label, explicit = true)
                handBack = { humanDone(notify = false) }
            } else {
                val page = extra[slot]?.takeIf { slot !in gone } ?: error(BrowserSlotArgs.notOpen(slot))
                check(page.owner.ownerReason == null) { "사용자가 브라우저를 조작 중이에요." }
                if (!touchToTakeover) page.owner.takeOver(label, explicit = true)
                page.seen = true
                updateDebugging()
                openSlotEpoch = null // a direct request is not tied to a notification card
                openSlotRequest.value = slot // the home tab strip selects this numbered tab
                handBack = {
                    if (openSlotRequest.value == slot) openSlotRequest.value = null
                    if (openSlotRequest.value == null) openSlotEpoch = null
                    page.owner.resumeAgent(notify = false)
                    updateDebugging()
                }
            }
            try {
                val intent = if (slot == 1) Intent(ctx, BrowserActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("reason", label)
                    .putExtra("touchToTakeover", touchToTakeover)
                else Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_SLOT, slot)
                // The accessibility service may start activities from the background; the application context may not.
                (AppBotA11yService.instance ?: ctx).startActivity(intent)
            } catch (e: Exception) {
                handBack()
                throw e
            }
            if (slot == 1) {
                if (touchToTakeover) "브라우저 열기를 요청했어요. 페이지를 터치하면 직접 조작할 수 있어요."
                else "직접 조작을 요청했어요. 완료를 누르면 앱봇이 이어서 조작해요."
            } else {
                if (touchToTakeover) "${slot}번 탭을 앞으로 가져왔어요. 페이지를 터치하면 직접 조작할 수 있어요."
                else "${slot}번 탭을 앞으로 가져왔어요. 직접 조작한 뒤 탭을 한 번 더 누르면 앱봇이 이어서 조작해요."
            }
        }
        // Android can drop a start, or put something else in front, without a word: say what the screen really shows.
        if (Looper.myLooper() == Looper.getMainLooper()) return asked
        val until = SystemClock.elapsedRealtime() + FRONT_MS
        val front = { if (slot == 1) BrowserActivity.inFront else MainActivity.topResumed }
        while (!front() && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        return if (front()) asked else "$asked $NOT_IN_FRONT"
    }

    /** Intent extra that asks MainActivity to show the home tab strip on the numbered browser slot it carries. */
    const val EXTRA_SLOT = "browser_slot"

    private const val FRONT_MS = 3_000L
    private const val NOT_IN_FRONT = "다만 브라우저가 아직 화면 앞에 뜨지 않았어요. 휴대폰에서 앱봇을 열어 주세요."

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

    fun humanDone(notify: Boolean = true) = onMain {
        if (ownership.resumeAgent(notify)) updateDebugging()
    }
}
