package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Pure state, crop and masking rules for the focusless mini lens: a small overlay that shows the
 * in-app browser's page title and a magnified crop around the focused element (or the top of the
 * page when nothing is focused) while AppBot is in the background and the agent drives the
 * browser. No Android types live here, so jvmhost compiles the same source and JVM unit tests
 * cover every rule.
 */

/** A rectangle in page pixels, origin at the top-left. */
data class LensRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
    val valid: Boolean get() = right > left && bottom > top
}

/** What the browser page reports for the lens: title, address, focus box, focus label and sensitivity hints. */
data class LensPageInfo(
    val tabId: Int,
    val title: String = "",
    val url: String = "",
    val focus: LensRect? = null,
    val focusSensitive: Boolean = false,
    val hasPasswordField: Boolean = false,
    val secureWindow: Boolean = false,
    /** Visible text or label of the focused node (never an input value); shown when no page pixels can be drawn. */
    val focusLabel: String = "",
)

/** What the mini lens shows. Every field the overlay renders comes from here. */
data class BrowserLensState(
    val visible: Boolean = false,
    val title: String = "",
    val domain: String = "",
    val cropRect: LensRect? = null,
    val masked: Boolean = false,
    val reason: String = "",
    val tabId: Int = 0,
    val enabled: Boolean = false,
    /** Browser slots being worked on right now; empty means none is open, so the lens hides itself. */
    val activeSlots: Set<Int> = emptySet(),
    val dismissed: Boolean = false,
    /** The page the owner swiped away; that same page stays hidden even after the slot went idle. */
    val dismissedUrl: String = "",
    val appInForeground: Boolean = false,
    val pageUrl: String = "",
    val focusLabel: String = "",
    /** True when the crop draw produced no page pixels (one flat colour), so the lens shows a text preview instead. */
    val cropBlank: Boolean = false,
)

/** Inputs that move the lens between shown, auto-hidden (AppBot in front) and dismissed. */
sealed class LensEvent {
    data class Page(
        val page: LensPageInfo,
        val screenW: Int,
        val screenH: Int,
        val enabled: Boolean = true,
        val appInForeground: Boolean = false,
    ) : LensEvent()
    data class AppForeground(val foreground: Boolean) : LensEvent()
    object SwipeDismiss : LensEvent()
    object TapOpen : LensEvent()
    /** The crop draw finished: [blank] means it painted no page pixels (an offscreen WebView does not draw). */
    data class CropBlank(val blank: Boolean) : LensEvent()
    object Disabled : LensEvent()
    object TabClosed : LensEvent()
    /** The browser slots actively being worked on right now (empty = none, so the lens auto-hides). */
    data class ActiveSlots(val slots: Set<Int>) : LensEvent()
}

/**
 * Which browser slots are actively being worked on, and for how long after their last touch.
 * A slot is active from its first touch until [idleMs] passes without another touch, or its tab
 * closes. With no active slot there is no browser work to show, so the lens stays hidden.
 * Time is monotonic milliseconds supplied by the caller ([android.os.SystemClock.elapsedRealtime]
 * in the app), never a wall clock.
 */
class LensSlotActivity(idleMs: Long = BrowserLensCore.SLOT_IDLE_MS) {
    private val idleMs = idleMs.coerceAtLeast(1L)
    private val touchedAt = HashMap<Int, Long>()

    /** Records browser work on [slot] at [nowMs] and answers the slots active right now. */
    fun touch(slot: Int, nowMs: Long): Set<Int> {
        expire(nowMs)
        touchedAt[slot] = nowMs
        return activeSet()
    }

    /** [slot]'s tab is gone: it stops counting at once, whatever its idle time. */
    fun closed(slot: Int, nowMs: Long): Set<Int> {
        expire(nowMs)
        touchedAt.remove(slot)
        return activeSet()
    }

    /** The slots still active at [nowMs]; idle ones are dropped. */
    fun active(nowMs: Long): Set<Int> {
        expire(nowMs)
        return activeSet()
    }

    /** When the next active slot goes idle, or null when none is active. */
    fun nextExpiryMs(nowMs: Long): Long? {
        expire(nowMs)
        return touchedAt.values.minOrNull()?.plus(idleMs)
    }

    /** Drops every active slot (the lens was turned off or the server stopped). */
    fun clear() = touchedAt.clear()

    private fun activeSet(): Set<Int> = touchedAt.keys.toSet()

    private fun expire(nowMs: Long) {
        touchedAt.entries.removeAll { nowMs - it.value >= idleMs }
    }
}

object BrowserLensCore {
    /** On by default (opt-out): the lens shows unless the owner's "browser_lens" preference turns it off. */
    const val DEFAULT_ENABLED = true
    /** A slot with no browser work for this long is no longer active, so the lens hides itself. */
    const val SLOT_IDLE_MS = 30_000L
    /** Card opacity over the screen behind it: a light glass tint, not a heavy dark rectangle. */
    const val OVERLAY_ALPHA = 0.48f
    /** Faint fill behind the crop image (never opaque black). */
    const val CROP_BG_ALPHA = 0.16f
    /** Faint fill behind the text preview shown when the crop is blank. */
    const val PREVIEW_BG_ALPHA = 0.24f
    /** A crop counts as blank (one flat colour) when this share of sampled pixels is the same colour. */
    const val UNIFORM_BLANK_RATIO = 0.99
    /** Evenly spaced sample points the overlay reads from a crop bitmap (grid x grid). */
    const val BLANK_SAMPLE_GRID = 8
    /** Most characters kept from the focused node's text or label. */
    const val MAX_FOCUS_LABEL_CHARS = 80
    /** Magnification of a focused node at zoom 1.0 is its padded box; the default magnifies 1.8x. */
    const val DEFAULT_ZOOM = 1.8f
    const val MIN_ZOOM = 1.0f
    const val MAX_ZOOM = 4.0f
    /** Width / height of the crop window. */
    const val CROP_ASPECT = 16f / 9f
    /** Breathing room around the focused node, as a fraction of its size on each side. */
    const val CONTENT_PADDING = 0.30f
    /** Share of the screen height shown from the top of the page when nothing is focused. */
    const val DEFAULT_TOP_BAND = 0.20f
    const val MAX_TITLE_CHARS = 60
    const val LENS_WIDTH_DP = 180
    const val MARGIN_END_DP = 12
    const val MARGIN_TOP_DP = 8
    const val CARD_PADDING_DP = 6
    const val CARD_CORNER_DP = 12
    const val CARD_BORDER_DP = 1
    const val SWIPE_DISMISS_DP = 48
    const val BORDER_ALPHA = 0.42f
    /** Short footer on the card: a tap opens the tab the lens shows. */
    const val TAP_HINT = "\uD0ED\uD558\uC5EC \uC5F4\uAE30"

    /** The card sits in the top-right corner of the screen. */
    enum class Anchor { TOP_END }
    val ANCHOR = Anchor.TOP_END

    /** What the overlay does with its card window after a state change. */
    enum class OverlayAction { DRAW, REMOVE }

    /**
     * The card window follows [BrowserLensState.visible]: a hidden state always removes the window,
     * so a state cleared by an idle slot or a closed tab can never leave an old card on screen.
     */
    fun overlayAction(state: BrowserLensState): OverlayAction =
        if (state.visible) OverlayAction.DRAW else OverlayAction.REMOVE

    /** Where a tap on the card takes the owner: the SDK tab's own full-screen browser, or the home tab strip. */
    enum class LensTapTarget { BROWSER_ACTIVITY, HOME_TAB }

    const val REASON_DISABLED = "disabled"
    const val REASON_NO_TAB = "no-tab"
    const val REASON_NO_ACTIVE_SLOT = "no-active-slot"
    const val REASON_SECURE = "secure-window"
    const val REASON_PASSWORD = "password"
    const val REASON_SENSITIVE_FIELD = "sensitive-field"
    const val REASON_AUTH_URL = "auth-url"
    const val REASON_CARD_URL = "card-url"

    /** Host labels and path tokens that hint a payment, card or account-recovery page. */
    private val cardHosts = setOf("pay", "payment", "checkout", "billing", "wallet", "bank", "secure", "card")
    private val cardTokens = setOf("payment", "checkout", "billing", "card", "cards", "pay", "wallet", "bank",
        "transfer", "password", "reset", "verify", "verification")

    /**
     * The crop rectangle shown in the lens, in page pixels.
     *
     * A focused node gets its padded box divided by [zoom] (larger zoom = tighter crop and a more
     * magnified result), keeping [CROP_ASPECT]. The crop never magnifies past [MAX_ZOOM] or shrinks
     * below [MIN_ZOOM], and it is always clamped inside the screen. With no usable focus (null,
     * degenerate or fully outside the screen) the top [DEFAULT_TOP_BAND] band of the page is shown.
     */
    fun computeLensCropRect(focus: LensRect?, screenW: Int, screenH: Int, zoom: Float = DEFAULT_ZOOM): LensRect? {
        if (screenW <= 0 || screenH <= 0) return null
        val f = focus?.let { intersectScreen(it, screenW, screenH) }
        if (f == null || !f.valid) return topBand(screenW, screenH)
        val z = if (zoom.isNaN()) DEFAULT_ZOOM else zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val paddedW = maxOf(f.width * (1f + 2f * CONTENT_PADDING), f.height * CROP_ASPECT * (1f + 2f * CONTENT_PADDING))
        var w = paddedW / z
        // Zoom never goes past MAX_ZOOM of the screen width, and never wider than MIN_ZOOM.
        val minW = screenW / MAX_ZOOM
        val maxW = screenW / MIN_ZOOM
        w = w.coerceIn(minOf(minW, maxW), maxW)
        var h = w / CROP_ASPECT
        if (h > screenH) { h = screenH.toFloat(); w = h * CROP_ASPECT }
        if (w > screenW) { w = screenW.toFloat(); h = w / CROP_ASPECT }
        val cw = w.toInt().coerceAtLeast(1)
        val ch = h.toInt().coerceAtLeast(1)
        val left = (f.centerX - cw / 2).coerceIn(0, maxOf(0, screenW - cw))
        val top = (f.centerY - ch / 2).coerceIn(0, maxOf(0, screenH - ch))
        return LensRect(left, top, left + cw, top + ch)
    }

    private fun topBand(screenW: Int, screenH: Int): LensRect {
        val h = (screenH * DEFAULT_TOP_BAND).toInt().coerceIn(1, screenH)
        return LensRect(0, 0, screenW, h)
    }

    private fun intersectScreen(r: LensRect, w: Int, h: Int): LensRect? {
        val l = maxOf(r.left, 0)
        val t = maxOf(r.top, 0)
        val rr = minOf(r.right, w)
        val b = minOf(r.bottom, h)
        if (rr <= l || b <= t) return null
        return LensRect(l, t, rr, b)
    }

    /**
     * Why the lens must mask this page, or null when a crop image may be drawn. A password field
     * anywhere on the page, a sensitive focused field, a secure window or an OAuth / card /
     * recovery address all mask; a masked lens never creates a crop image.
     */
    fun shouldMaskLens(page: LensPageInfo): String? =
        shouldMaskLens(page.url, page.hasPasswordField, page.focusSensitive, page.secureWindow)

    fun shouldMaskLens(url: String, hasPasswordField: Boolean = false, focusSensitive: Boolean = false,
                       secureWindow: Boolean = false): String? = when {
        secureWindow -> REASON_SECURE
        hasPasswordField -> REASON_PASSWORD
        focusSensitive -> REASON_SENSITIVE_FIELD
        else -> sensitiveUrlReason(url)
    }

    /** Asked right before drawing: the live page must still be the one the probe judged, and its address unmasked. */
    fun mayDraw(probedUrl: String, liveUrl: String?): Boolean = liveUrl == probedUrl && shouldMaskLens(probedUrl) == null

    fun sensitiveUrlReason(url: String): String? {
        if (TabStatus.looksLikeLogin(url)) return REASON_AUTH_URL
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val host = u.host?.lowercase() ?: return null
        if (host.substringBefore('.') in cardHosts) return REASON_CARD_URL
        val tokens = u.path.orEmpty().lowercase().split('/', '-', '_', '.').filter { it.isNotBlank() }
        if (tokens.any { it in cardTokens }) return REASON_CARD_URL
        return null
    }

    /**
     * Slot 1 is the SDK tab, which has its own full-screen browser (BrowserActivity). Slots 2..9 are the
     * numbered tabs the home tab strip shows, so a tap there has to select that tab in the strip instead;
     * opening the slot 1 browser would show the wrong page.
     */
    fun tapTarget(slot: Int): LensTapTarget = if (slot <= 1) LensTapTarget.BROWSER_ACTIVITY else LensTapTarget.HOME_TAB

    /** The slot a tap opens: the tab the lens shows, else the slot it was last refreshed for. */
    fun tapSlot(tabId: Int, lastSlot: Int): Int = if (tabId > 0) tabId else lastSlot.coerceAtLeast(1)

    fun domainOf(url: String): String =
        (runCatching { java.net.URI(url).host }.getOrNull() ?: "").lowercase().removePrefix("www.")

    /** One line, capped; a masked page falls back to its domain when the title is empty. */
    fun cleanTitle(title: String, masked: Boolean, url: String): String {
        val t = title.replace(Regex("\\s+"), " ").trim().take(MAX_TITLE_CHARS)
        return if (!masked) t else t.ifEmpty { domainOf(url) }
    }

    /**
     * True when the sampled pixels are one flat colour (e.g. RGB(14,14,18) from a WebView that drew no
     * frame). An empty sample is blank; so is any set where at least [UNIFORM_BLANK_RATIO] of the
     * samples share the most common colour.
     */
    fun isUniformSample(argbSamples: IntArray): Boolean {
        if (argbSamples.isEmpty()) return true
        val counts = HashMap<Int, Int>(argbSamples.size * 2)
        var best = 0
        for (c in argbSamples) {
            val n = (counts[c] ?: 0) + 1
            counts[c] = n
            if (n > best) best = n
        }
        return best * 100 >= argbSamples.size * (UNIFORM_BLANK_RATIO * 100f).toInt()
    }

    /** A crop bitmap with no pixels, or only flat-colour samples, has no page frame to show. */
    fun isUniformBlankBitmap(width: Int, height: Int, argbSamples: IntArray): Boolean =
        width <= 0 || height <= 0 || isUniformSample(argbSamples)

    /** One line from the focused node's text or label, capped. */
    fun cleanFocusLabel(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim().take(MAX_FOCUS_LABEL_CHARS)

    /**
     * The text preview shown instead of a blank crop: at most two lines — the focused node label (or
     * the page title when there is none), then the domain. A masked page never reaches this.
     */
    fun fallbackLines(title: String, domain: String, focusLabel: String): List<String> {
        val d = domain.trim()
        val label = cleanFocusLabel(focusLabel)
        val clean = title.replace(Regex("\\s+"), " ").trim().take(MAX_FOCUS_LABEL_CHARS).ifEmpty { d }
        val first = label.ifEmpty { clean }
        val lines = ArrayList<String>(2)
        if (first.isNotEmpty()) lines.add(first)
        if (d.isNotEmpty() && d != first) lines.add(d)
        return lines
    }

    /** The whole lens state machine: default on (opt-out), background shows, AppBot in front hides, swipe dismisses, tap reopens. */
    fun reduce(state: BrowserLensState, event: LensEvent): BrowserLensState = when (event) {
        is LensEvent.Page -> pageState(state, event)
        is LensEvent.AppForeground ->
            if (event.foreground) state.copy(appInForeground = true, visible = false)
            else state.copy(appInForeground = false, visible = canShow(state.copy(appInForeground = false)))
        LensEvent.SwipeDismiss -> state.copy(dismissed = true, visible = false, dismissedUrl = state.pageUrl)
        LensEvent.TapOpen -> {
            val opened = state.copy(dismissed = false, dismissedUrl = "")
            opened.copy(visible = canShow(opened))
        }
        is LensEvent.CropBlank -> state.copy(cropBlank = event.blank)
        LensEvent.Disabled -> state.copy(visible = false, enabled = false, title = "", domain = "", cropRect = null,
            masked = false, reason = REASON_DISABLED, tabId = 0, activeSlots = emptySet(), dismissed = false,
            dismissedUrl = "", pageUrl = "", focusLabel = "", cropBlank = false)
        LensEvent.TabClosed -> state.copy(visible = false, title = "", domain = "", cropRect = null, masked = false,
            reason = REASON_NO_TAB, tabId = 0, dismissed = false, dismissedUrl = "", pageUrl = "", focusLabel = "",
            cropBlank = false)
        is LensEvent.ActiveSlots -> activeSlotsState(state, event.slots)
    }

    /**
     * The active slots changed. A page whose own slot is no longer active is cleared at once (like a
     * closed tab), so an idle slot never keeps showing its old page while another slot works; a page
     * of a still-active slot stays up unless otherwise hidden.
     */
    private fun activeSlotsState(prev: BrowserLensState, slots: Set<Int>): BrowserLensState {
        val active = slots.filterTo(HashSet()) { it > 0 }
        if (prev.tabId != 0 && prev.tabId !in active) return prev.copy(visible = false, title = "", domain = "",
            cropRect = null, masked = false, reason = REASON_NO_ACTIVE_SLOT, tabId = 0, activeSlots = active,
            dismissed = false, pageUrl = "", focusLabel = "", cropBlank = false)
        val next = prev.copy(activeSlots = active)
        return next.copy(visible = canShow(next))
    }

    private fun canShow(s: BrowserLensState): Boolean =
        s.enabled && s.tabId in s.activeSlots && !s.appInForeground && !s.dismissed &&
            (s.masked || (s.cropRect?.valid == true))

    private fun pageState(prev: BrowserLensState, e: LensEvent.Page): BrowserLensState {
        if (!e.enabled) return reduce(prev, LensEvent.Disabled)
        val p = e.page
        // A page answer from a slot that is not active (a probe that finished after it went idle) is ignored.
        if (p.tabId !in prev.activeSlots) return prev.copy(visible = canShow(prev))
        val why = shouldMaskLens(p)
        val masked = why != null
        val samePage = prev.tabId == p.tabId && prev.pageUrl == p.url
        // A page the owner swiped away stays away when the same address comes back after an idle gap.
        val dismissedBySwipe = prev.dismissedUrl.isNotEmpty() && prev.dismissedUrl == p.url
        val dismissed = (samePage && prev.dismissed) || dismissedBySwipe
        val crop = if (masked) null else computeLensCropRect(p.focus, e.screenW, e.screenH)
        val next = prev.copy(
            enabled = true,
            tabId = p.tabId,
            pageUrl = p.url,
            domain = domainOf(p.url),
            title = cleanTitle(p.title, masked, p.url),
            masked = masked,
            reason = why ?: "",
            cropRect = crop,
            dismissed = dismissed,
            dismissedUrl = if (dismissed) p.url else "",
            appInForeground = e.appInForeground,
            focusLabel = if (masked) "" else cleanFocusLabel(p.focusLabel),
            cropBlank = false,
        )
        return next.copy(visible = canShow(next))
    }

    /**
     * WebView page probe. evaluateJavascript answers the JSON-quoted text of this string; a
     * page that cannot be asked answers "null" and the lens keeps its last state.
     */
    const val PROBE_SCRIPT: String = """(function(){try{
var a=document.activeElement,rect=null,sensitive=false,label='';
function attr(el,n){try{return(el&&el.getAttribute&&el.getAttribute(n))||''}catch(e){return''}}
if(a&&a!==document.body&&a!==document.documentElement){var r=a.getBoundingClientRect();
if(r.width>0&&r.height>0)rect=[Math.round(r.left),Math.round(r.top),Math.round(r.right),Math.round(r.bottom)];
var ac=(attr(a,'autocomplete')||'').toLowerCase();
var nm=[attr(a,'name'),attr(a,'id'),attr(a,'aria-label'),attr(a,'placeholder'),a.type||''].join(' ').toLowerCase();
sensitive=(a.type==='password')||/(current-password|new-password|one-time-code|(^| )cc-)/.test(ac)||
/passw|passcode|pwd|secret|otp|cvc|cvv|card|\uBE44\uBC00\uBC88\uD638|\uC554\uD638/.test(nm);
if(!sensitive){var lt=(attr(a,'aria-label')||attr(a,'placeholder')||attr(a,'title')||a.innerText||a.textContent||'').replace(/\s+/g,' ').trim();
if(!lt&&a.tagName)lt=a.tagName.toLowerCase();label=lt.slice(0,120);}}
if(a&&a.tagName==='IFRAME')sensitive=true;
var secret='input[type=password],input[autocomplete*="one-time-code"],input[autocomplete*="current-password"],input[autocomplete*="new-password"],input[autocomplete*="cc-"]';
function has(root,depth){if(root.querySelector(secret))return true;if(depth>3)return true;
var all=root.querySelectorAll('*');for(var i=0;i<all.length;i++){var el=all[i];
if(el.shadowRoot&&has(el.shadowRoot,depth+1))return true;
if(el.tagName==='IFRAME'){var d=null;try{d=el.contentDocument}catch(e){}if(d&&has(d,depth+1))return true}}return false}
var pw=has(document,0);
if(pw||sensitive)label='';
return JSON.stringify({title:document.title||'',url:location.href||'',focus:rect,focusSensitive:sensitive,hasPasswordField:pw,focusLabel:label});
}catch(e){return null}})()"""

    /** Reads the probe answer (a JSON-quoted JSON object, or the object text itself). */
    fun parseProbeAnswer(raw: String?, tabId: Int, secureWindow: Boolean = false): LensPageInfo? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val text = runCatching {
            val v = org.json.JSONTokener(raw).nextValue()
            if (v is String) v else null
        }.getOrNull() ?: raw
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val arr = o.optJSONArray("focus")
        val focus = if (arr != null && arr.length() == 4) LensRect(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3)) else null
        return LensPageInfo(
            tabId = tabId,
            title = o.optString("title", ""),
            url = o.optString("url", ""),
            focus = focus,
            focusSensitive = o.optBoolean("focusSensitive", false),
            hasPasswordField = o.optBoolean("hasPasswordField", false),
            secureWindow = secureWindow,
            focusLabel = o.optString("focusLabel", ""),
        )
    }
}
