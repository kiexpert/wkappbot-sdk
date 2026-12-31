package kr.kivilab.appbot

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Android side of the focusless mini lens. Everything about WHAT to show and WHEN lives in
 * [BrowserLensCore] (pure, unit tested); this object only reads the page probe, draws the crop and
 * puts the small translucent card in the top-right corner while AppBot is in the background.
 *
 * On by default (opt-out): shows unless the "browser_lens" preference key "enabled" is set to false ([BrowserLensCore.DEFAULT_ENABLED]).
 * Only while at least one browser slot is being worked on: a slot counts as active from an agent
 * browser operation until [BrowserLensCore.SLOT_IDLE_MS] passes without another one (or its tab
 * closes), so with no active slot the card hides itself instead of staying on screen.
 * Needs the draw-over-other-apps permission; without it every call quietly does nothing.
 * The window is FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN so it never
 * takes keyboard focus from the owner's chat; only a tap (reopen the browser tab) or a swipe
 * (dismiss) is handled, and nothing else on the screen is blocked.
 */
object BrowserLens {
    const val PREFS = "browser_lens"
    const val KEY_ENABLED = "enabled"
    private const val REFRESH_DELAY_MS = 150L

    private val main = Handler(Looper.getMainLooper())
    private var state = BrowserLensState()
    @Volatile private var overlay: LinearLayout? = null
    private var titleView: TextView? = null
    private var cropView: ImageView? = null
    private var previewView: TextView? = null
    private var maskView: TextView? = null
    private var wm: WindowManager? = null
    private var lastWeb: WeakReference<WebView>? = null
    private var lastSlot = 1
    private var lastCtx: Context? = null
    private var started = 0
    private var lifecycleRegistered = false
    private var probeToken = 0
    private val slots = LensSlotActivity()
    private val refreshRunnable = Runnable { probeLatest() }
    private val idleRunnable = Runnable { checkSlotIdle() }

    /** Last failure of an overlay call, for diagnosis. Never cleared by a later success. */
    @Volatile
    var lastError: String? = null
        private set

    fun isEnabled(ctx: Context): Boolean = runCatching {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, BrowserLensCore.DEFAULT_ENABLED)
    }.getOrDefault(BrowserLensCore.DEFAULT_ENABLED)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        runCatching {
            val app = ctx.applicationContext
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        }.onFailure { lastError = it.toString() }
        if (!enabled) main.post {
            forgetPage()
            clearSlots()
            state = BrowserLensCore.reduce(state, LensEvent.Disabled)
            render(null)
        }
    }

    /** The server is stopping: nothing of the lens stays on screen. */
    fun shutdown() {
        main.post {
            forgetPage()
            clearSlots()
            state = BrowserLensCore.reduce(state, LensEvent.Disabled)
            render(null)
        }
    }

    private fun clearSlots() {
        main.removeCallbacks(idleRunnable)
        slots.clear()
    }

    /** Drops the pending refresh, the answer of a probe in flight and the page it would draw. */
    private fun forgetPage() {
        probeToken++
        main.removeCallbacks(refreshRunnable)
        lastWeb = null
    }

    /**
     * Called from the in-app browser after the page or its focus changed. A no-op while the
     * owner turned the lens off, so the browser path is unchanged when disabled; also a no-op
     * without draw-over-other-apps permission, so nothing is armed or probed there either. If
     * the permission was revoked while a card was up, the card and its probe are cleared.
     */
    fun requestRefresh(ctx: Context, web: WebView, slot: Int = 1) {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return
        if (!Settings.canDrawOverlays(app)) {
            // Permission can go away while the card is on screen: drop it so no stale or
            // detached window survives. With no card there is nothing to clear and no post.
            if (overlay != null) main.post {
                forgetPage()
                lastCtx?.let { removeOverlay(it) }
            }
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) armRefresh(app, web, slot)
        else main.post { armRefresh(app, web, slot) }
    }

    /** Called when a browser tab goes away so its lens disappears with it. */
    fun onTabClosed(tabId: Int) {
        main.post {
            closeSlot(tabId)
            if (lastSlot == tabId) {
                lastSlot = 1
                forgetPage()
            }
            if (state.tabId == tabId) {
                state = BrowserLensCore.reduce(state, LensEvent.TabClosed)
                render(null)
            }
        }
    }

    /**
     * An agent browser operation touched [slot]: that slot is active until the idle window passes
     * with no further operation (or its tab closes). With no active slot the card hides itself.
     */
    fun onSlotWork(slot: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) touchSlot(slot) else main.post { touchSlot(slot) }
    }

    private fun touchSlot(slot: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        publishSlots(slots.touch(slot, now))
        scheduleIdleCheck(now)
    }

    private fun closeSlot(slot: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        publishSlots(slots.closed(slot, now))
        scheduleIdleCheck(now)
    }

    /** Main thread only. Re-checks when the next active slot goes idle. */
    private fun scheduleIdleCheck(now: Long) {
        main.removeCallbacks(idleRunnable)
        val at = slots.nextExpiryMs(now) ?: return
        main.postDelayed(idleRunnable, (at - now).coerceAtLeast(1L))
    }

    private fun checkSlotIdle() {
        val now = android.os.SystemClock.elapsedRealtime()
        publishSlots(slots.active(now))
        scheduleIdleCheck(now)
    }

    /**
     * Main thread only. Drops slots whose idle window passed while no timer ran (a device sleep stops
     * postDelayed, not elapsedRealtime), then answers whether any slot is still active.
     */
    private fun pruneSlots(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        publishSlots(slots.active(now))
        scheduleIdleCheck(now)
        return state.activeSlots.isNotEmpty()
    }

    /** Main thread only. The card window follows the core state: a hidden state removes it at once. */
    private fun publishSlots(active: Set<Int>) {
        if (state.activeSlots == active) return
        state = BrowserLensCore.reduce(state, LensEvent.ActiveSlots(active))
        if (BrowserLensCore.overlayAction(state) == BrowserLensCore.OverlayAction.REMOVE) render(null)
    }

    private fun armRefresh(ctx: Context, web: WebView, slot: Int) {
        lastCtx = ctx
        lastWeb = WeakReference(web)
        lastSlot = slot
        ensureLifecycle(ctx)
        main.removeCallbacks(refreshRunnable)
        main.postDelayed(refreshRunnable, REFRESH_DELAY_MS)
    }

    private fun ensureLifecycle(ctx: Context) {
        if (lifecycleRegistered) return
        val app = ctx.applicationContext as? Application ?: return
        lifecycleRegistered = true
        started = if (appInForegroundNow(app)) 1 else 0
        state = state.copy(appInForeground = started > 0)
        runCatching {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {
                    started += 1
                    onForeground(true)
                }
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {
                    started = maxOf(0, started - 1)
                    if (started == 0) onForeground(false)
                }
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        }.onFailure { lastError = it.toString() }
    }

    private fun appInForegroundNow(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val me = am.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }
        // A foreground service alone ranks above "visible": only an activity on screen ranks FOREGROUND.
        me != null && me.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    private fun onForeground(foreground: Boolean) {
        main.post {
            state = BrowserLensCore.reduce(state, LensEvent.AppForeground(foreground))
            if (foreground) render(null) else scheduleRebuild()
        }
    }

    private fun scheduleRebuild() {
        val ctx = lastCtx ?: return
        if (!pruneSlots()) { render(null); return }
        val web = lastWeb?.get()
        if (web == null || !state.enabled) { render(null); return }
        if (!isEnabled(ctx)) { render(null); return }
        armRefresh(ctx, web, lastSlot)
    }

    private fun probeLatest() {
        val ctx = lastCtx ?: return
        if (!pruneSlots()) { render(null); return }
        val web = lastWeb?.get() ?: return
        if (!isEnabled(ctx)) {
            state = BrowserLensCore.reduce(state, LensEvent.Disabled)
            render(null)
            return
        }
        // No draw-over-other-apps permission: quietly do nothing (no prompt, no crash).
        if (!Settings.canDrawOverlays(ctx)) { removeOverlay(ctx); return }
        val token = ++probeToken
        runCatching {
            web.evaluateJavascript(BrowserLensCore.PROBE_SCRIPT) { raw ->
                if (token != probeToken || !isEnabled(ctx)) return@evaluateJavascript
                val page = BrowserLensCore.parseProbeAnswer(raw, lastSlot) ?: return@evaluateJavascript
                val scaled = scaleFocus(page.focus, web)
                val w = if (web.width > 0) web.width else 1080
                val h = if (web.height > 0) web.height else 1920
                state = BrowserLensCore.reduce(state, LensEvent.Page(
                    page = page.copy(focus = scaled),
                    screenW = w,
                    screenH = h,
                    enabled = true,
                    appInForeground = started > 0,
                ))
                render(web)
            }
        }.onFailure { lastError = it.toString() }
    }

    /** Focus boxes come from getBoundingClientRect in CSS px; the WebView draws at its scale (density * zoom). */
    @Suppress("DEPRECATION")
    private fun scaleFocus(r: LensRect?, web: WebView): LensRect? {
        if (r == null) return null
        val scale = runCatching { web.scale }.getOrNull()?.takeIf { it > 0f }
            ?: web.resources.displayMetrics.density
        fun s(v: Int): Int = Math.round(v * scale)
        return LensRect(s(r.left), s(r.top), s(r.right), s(r.bottom))
    }

    private fun render(web: WebView?) {
        val ctx = lastCtx ?: return
        if (!state.visible) { removeOverlay(ctx); return }
        if (!Settings.canDrawOverlays(ctx)) { removeOverlay(ctx); return }
        val card = ensureOverlay(ctx) ?: return
        // The page may have moved on since the probe: then nothing of it is drawn, and its old title is not shown.
        val moved = !state.masked && web != null && !BrowserLensCore.mayDraw(state.pageUrl, web.url)
        if (state.masked || moved) {
            // Masked: never draw a crop image; only the lock badge and the title (or the domain).
            titleView?.visibility = View.GONE
            cropView?.visibility = View.GONE
            cropView?.setImageDrawable(null)
            previewView?.visibility = View.GONE
            maskView?.visibility = View.VISIBLE
            maskView?.text = "\uD83D\uDD12 " + (if (moved) "" else state.title.ifEmpty { state.domain }).ifEmpty { "민감한 화면" }
        } else {
            maskView?.visibility = View.GONE
            titleView?.visibility = View.VISIBLE
            titleView?.text = state.title.ifEmpty { state.domain }
            val crop = state.cropRect
            val bmp = if (crop != null && crop.valid && web != null) renderCrop(web, crop) else null
            // An offscreen WebView draws no page frame: its draw() paints one flat colour. Show a
            // clean text preview instead of a black rectangle.
            val blank = bmp == null || isBlankBitmap(bmp)
            if (state.cropBlank != blank) state = BrowserLensCore.reduce(state, LensEvent.CropBlank(blank))
            if (bmp != null && !blank) {
                previewView?.visibility = View.GONE
                cropView?.setImageBitmap(bmp)
                cropView?.visibility = View.VISIBLE
            } else {
                cropView?.visibility = View.GONE
                cropView?.setImageDrawable(null)
                val lines = BrowserLensCore.fallbackLines(state.title, state.domain, state.focusLabel)
                previewView?.text = lines.joinToString("\n").ifEmpty { "미리보기 없음" }
                previewView?.visibility = View.VISIBLE
            }
        }
        if (card.visibility != View.VISIBLE) card.visibility = View.VISIBLE
    }

    private fun renderCrop(web: WebView, crop: LensRect): Bitmap? = runCatching {
        val w = if (web.width > 0) web.width else 1080
        val h = if (web.height > 0) web.height else 1920
        val cw = crop.width.coerceIn(1, w)
        val ch = crop.height.coerceIn(1, h)
        val l = crop.left.coerceIn(0, w - cw)
        val t = crop.top.coerceIn(0, h - ch)
        val bmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.translate(-l.toFloat(), -t.toFloat())
        web.draw(canvas)
        bmp
    }.onFailure { lastError = it.toString() }.getOrNull()

    /** Reads an evenly spaced grid of pixels and asks the pure rule whether it is one flat colour. */
    private fun isBlankBitmap(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        val grid = BrowserLensCore.BLANK_SAMPLE_GRID
        val samples = IntArray(grid * grid)
        var i = 0
        for (r in 0 until grid) {
            val y = ((r + 0.5f) * h / grid).toInt().coerceIn(0, h - 1)
            for (c in 0 until grid) {
                val x = ((c + 0.5f) * w / grid).toInt().coerceIn(0, w - 1)
                samples[i++] = bmp.getPixel(x, y)
            }
        }
        return BrowserLensCore.isUniformBlankBitmap(w, h, samples)
    }

    private fun ensureOverlay(ctx: Context): LinearLayout? {
        overlay?.let { return it }
        return runCatching {
            val w = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm = w
            val pad = dp(ctx, BrowserLensCore.CARD_PADDING_DP.toFloat())
            val title = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setShadowLayer(3f, 0f, 1f, Color.BLACK)
            }
            val image = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                // Faint translucent fill only: never an opaque black box under the crop.
                setBackgroundColor(Color.argb((BrowserLensCore.CROP_BG_ALPHA * 255f).toInt(), 16, 17, 22))
            }
            val preview = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(ctx, 8f), pad, dp(ctx, 8f), pad)
                setBackgroundColor(Color.argb((BrowserLensCore.PREVIEW_BG_ALPHA * 255f).toInt(), 16, 17, 22))
            }
            val mask = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundColor(Color.rgb(28, 29, 36))
                setPadding(dp(ctx, 8f), pad, dp(ctx, 8f), pad)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val hint = TextView(ctx).apply {
                setTextColor(Color.argb(190, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.END
                text = BrowserLensCore.TAP_HINT
            }
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, BrowserLensCore.CARD_CORNER_DP.toFloat()).toFloat()
                    // Dark translucent scrim: the screen behind stays faintly visible, text stays crisp.
                    setColor(Color.argb((BrowserLensCore.OVERLAY_ALPHA * 255f).toInt(), 16, 17, 22))
                    setStroke(dp(ctx, BrowserLensCore.CARD_BORDER_DP.toFloat()).coerceAtLeast(1),
                        Color.argb((BrowserLensCore.BORDER_ALPHA * 255f).toInt(), 255, 255, 255))
                }
                addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(image, LinearLayout.LayoutParams(dp(ctx, BrowserLensCore.LENS_WIDTH_DP.toFloat()),
                    dp(ctx, BrowserLensCore.LENS_WIDTH_DP / BrowserLensCore.CROP_ASPECT)))
                addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(mask, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                visibility = View.GONE
                // The card is for the owner's eyes: not a node the a11y tools read.
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            titleView = title
            cropView = image
            previewView = preview
            maskView = mask

            var downX = 0f
            var downY = 0f
            card.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; true }
                    MotionEvent.ACTION_UP -> {
                        val slop = dp(ctx, BrowserLensCore.SWIPE_DISMISS_DP.toFloat())
                        val dx = Math.abs(e.rawX - downX)
                        val dy = Math.abs(e.rawY - downY)
                        if (dx >= slop || dy >= slop) {
                            state = BrowserLensCore.reduce(state, LensEvent.SwipeDismiss)
                            render(null)
                        } else {
                            state = BrowserLensCore.reduce(state, LensEvent.TapOpen)
                            openBrowserTab(ctx)
                        }
                        true
                    }
                    else -> true
                }
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    // Screenshots and screen capture see nothing of a page crop.
                    WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(ctx, BrowserLensCore.MARGIN_END_DP.toFloat())
                y = statusBarHeight(ctx) + dp(ctx, BrowserLensCore.MARGIN_TOP_DP.toFloat())
            }
            w.addView(card, lp)
            overlay = card
            card
        }.onFailure { lastError = it.toString() }.getOrNull()
    }

    /**
     * A tap opens the tab the lens shows, on the display the card is on (the phone screen). The SDK tab
     * (slot 1) keeps its own full-screen BrowserActivity; a numbered tab (slots 2..9) lives in the home
     * tab strip, so the strip is asked to select that slot and AppBot opens with it in front.
     */
    private fun openBrowserTab(ctx: Context) {
        val slot = BrowserLensCore.tapSlot(state.tabId, lastSlot)
        val home = BrowserLensCore.tapTarget(slot) == BrowserLensCore.LensTapTarget.HOME_TAB
        if (home) BrowserController.requestOpenSlot(slot)
        runCatching {
            // The card is on the phone screen: open on that display even when AppBot's task sits on a DeX monitor.
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
            if (home) {
                (AppBotA11yService.instance ?: ctx).startActivity(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), options.toBundle())
            } else {
                ctx.startActivity(Intent(ctx, BrowserActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("reason", "\uBBF8\uB2C8 \uB3CB\uBCF4\uAE30"), options.toBundle())
            }
        }.onFailure {
            if (home) BrowserController.clearOpenSlotRequest(slot) // nothing opened: do not jump to it on a later launch
            lastError = it.toString()
        }
    }

    private fun removeOverlay(ctx: Context) {
        val v = overlay ?: return
        val w = wm ?: (ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        runCatching { w?.removeView(v) }.onFailure { lastError = it.toString() }
        overlay = null
        titleView = null
        cropView = null
        previewView = null
        maskView = null
        wm = null
    }

    private fun statusBarHeight(ctx: Context): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) ctx.resources.getDimensionPixelSize(id) else dp(ctx, 24f)
    }

    private fun dp(ctx: Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
