package kr.kivilab.appbot

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Message
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/** A root WebView and its real Chromium auxiliary browsing contexts. Never shares slots. */
internal class BrowserWindowGroup(
    val root: WebView,
    private val onRootLabel: (String?) -> Unit,
) {
    private data class Child(val view: WebView, val opener: WebView)
    private val children = mutableListOf<Child>()
    private val committedUrls = mutableMapOf<WebView, String>()
    private var active = root
    private var host: FrameLayout? = null
    private var touch: (() -> Unit)? = null
    private var changed: (() -> Unit)? = null
    private var disposed = false
    val closeable get() = active !== root
    val size get() = children.size

    init { configureWindowCallbacks(root) }

    fun mount(host: FrameLayout, touch: () -> Unit, changed: () -> Unit) {
        if (disposed) return
        if (this.host !== host) this.host?.let(::unmount)
        this.host = host
        this.touch = touch
        this.changed = changed
        render()
    }

    fun unmount(expected: FrameLayout) {
        if (host !== expected) return
        detach()
        host = null
        touch = null
        changed = null
    }

    private fun detach() {
        val container = host ?: return
        (container.getChildAt(0) as? WebView)?.setOnTouchListener(null)
        container.removeAllViews()
    }

    private fun render() {
        val container = host ?: return
        if (active.parent !== container) {
            detach()
            (active.parent as? ViewGroup)?.removeView(active)
            active.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) touch?.invoke()
                false
            }
            container.addView(active, FrameLayout.LayoutParams(-1, -1))
        }
        changed?.invoke()
    }

    // Use the browser-reported committed origin, not a target supplied by an untrusted popup.
    fun activeOrigin(): String? = BrowserPageIdentity.origin(committedUrls[active])
    fun windowLabels(): List<String> = (listOf(root) + children.map { it.view }).mapIndexed { i, view ->
        val title = BrowserPageIdentity.title(view.title)
        val origin = BrowserPageIdentity.origin(committedUrls[view])
        val label = when {
            title != null && origin != null -> "$title · $origin"
            title != null -> title
            origin != null -> origin
            else -> "불러오는 중"
        }
        if (i == 0) "원본 탭 · $label" else label
    }
    fun activeIndex(): Int = (listOf(root) + children.map { it.view }).indexOf(active)
    fun isMountedBy(container: FrameLayout): Boolean = host === container
    /** Bind menu actions to a WebView identity, never to an index that can be reused. */
    fun openActions(): List<() -> Unit> = (listOf(root) + children.map { it.view }).map { view ->
        { if (!disposed && (view === root || children.any { it.view === view })) { active = view; render() } }
    }

    fun closeActive(): Boolean {
        if (active === root) return false
        close(active)
        return true
    }

    private fun close(view: WebView) {
        val child = children.firstOrNull { it.view === view } ?: return
        // Descendants close first. Return to the surviving opener if the shown child closes.
        children.filter { it.opener === view }.toList().forEach { close(it.view) }
        if (active === view) {
            active = child.opener
            render()
        }
        children.remove(child)
        committedUrls.remove(view)
        view.setOnTouchListener(null)
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        changed?.invoke()
    }

    fun resetChildren() {
        if (disposed) return
        active = root
        render()
        // Every popup belongs to this group, including windows spawned by other popups.
        children.toList().asReversed().forEach { close(it.view) }
    }

    fun dispose() {
        if (disposed) return
        host?.let(::unmount)
        resetChildren()
        root.webChromeClient = null
        committedUrls.clear()
        disposed = true
    }

    fun started(view: WebView, url: String) {
        if (!hasPage(view)) return
        committedUrls.remove(view)
        if (view === root) onRootLabel(BrowserPageIdentity.origin(url))
        if (active === view) changed?.invoke()
    }

    fun committed(view: WebView, url: String) {
        if (!hasPage(view)) return
        committedUrls[view] = url
        if (view === root) updateLabel()
        if (active === view) changed?.invoke()
    }

    private fun hasPage(view: WebView): Boolean = !disposed && (view === root || children.any { it.view === view })

    private fun updateLabel() {
        onRootLabel(BrowserPageIdentity.title(root.title) ?: BrowserPageIdentity.origin(committedUrls[root]))
    }

    private fun configureWindowCallbacks(page: WebView) {
        page.settings.setSupportMultipleWindows(true)
        page.settings.javaScriptCanOpenWindowsAutomatically = false
        page.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (disposed) return
                if (view === root) updateLabel()
                if (view === active) changed?.invoke()
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // There is no reliable originating frame identity in this callback. Only a
                // user gesture in the rendered context can open a window, and the destination
                // is visibly identified by native chrome, never by the opener's title.
                if (disposed || !isUserGesture || view !== active || view.parent !== host ||
                    host?.isShown != true || !view.isAttachedToWindow || !view.hasWindowFocus()) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                return addChild(view, transport, resultMsg)
            }

            override fun onCloseWindow(window: WebView) { if (!disposed) close(window) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun addChild(opener: WebView, transport: WebView.WebViewTransport, resultMsg: Message): Boolean {
        val child = WebView(opener.context.applicationContext)
        child.settings.javaScriptEnabled = true
        child.settings.domStorageEnabled = true
        child.settings.allowFileAccess = false
        child.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(child, CookieManager.getInstance().acceptThirdPartyCookies(opener))
        child.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !BrowserPageIdentity.canLoadChild(request.url.toString())

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (!BrowserPageIdentity.canLoadChild(url)) { view.stopLoading(); close(view); return }
                started(view, url)
            }

            override fun onPageCommitVisible(view: WebView, url: String) { committed(view, url) }
        }
        configureWindowCallbacks(child)
        children.add(Child(child, opener))
        transport.webView = child
        resultMsg.sendToTarget()
        active = child
        render()
        return true
    }
}
