package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserLensTest {
    private val w = 1080
    private val h = 1920

    private fun page(
        url: String = "https://example.com/docs",
        title: String = "Example Docs",
        focus: LensRect? = LensRect(400, 800, 700, 880),
        focusSensitive: Boolean = false,
        password: Boolean = false,
        secure: Boolean = false,
        tabId: Int = 1,
        focusLabel: String = "",
    ) = LensPageInfo(tabId, title, url, focus, focusSensitive, password, secure, focusLabel)

    @Test fun lensIsOnByDefaultAndTranslucentInTheTopRightCorner() {
        assertTrue(BrowserLensCore.DEFAULT_ENABLED)
        // Light glass tint: translucent, not the old heavy 0.82 dark rectangle.
        assertTrue(BrowserLensCore.OVERLAY_ALPHA in 0.45f..0.55f)
        assertTrue(BrowserLensCore.BORDER_ALPHA > 0f)
        assertTrue(BrowserLensCore.CROP_BG_ALPHA in 0.01f..0.35f)
        assertTrue(BrowserLensCore.PREVIEW_BG_ALPHA in 0.01f..0.35f)
        assertEquals(BrowserLensCore.Anchor.TOP_END, BrowserLensCore.ANCHOR)
        assertTrue(BrowserLensCore.MARGIN_END_DP > 0 && BrowserLensCore.MARGIN_TOP_DP > 0)
        assertTrue(BrowserLensCore.DEFAULT_ZOOM > BrowserLensCore.MIN_ZOOM && BrowserLensCore.DEFAULT_ZOOM <= BrowserLensCore.MAX_ZOOM)
        assertEquals(false, BrowserLensState().visible)
    }

    @Test fun aFocusedNodeGetsAnAspectLockedCropInsideTheScreen() {
        val f = LensRect(400, 800, 700, 880)
        val crop = BrowserLensCore.computeLensCropRect(f, w, h)!!
        assertTrue(crop.valid)
        assertEquals(BrowserLensCore.CROP_ASPECT, crop.width.toFloat() / crop.height, 0.05f)
        assertTrue("center x", crop.left <= f.centerX && f.centerX <= crop.right)
        assertTrue("center y", crop.top <= f.centerY && f.centerY <= crop.bottom)
        assertTrue(crop.left >= 0 && crop.top >= 0 && crop.right <= w && crop.bottom <= h)
        // A focused line of text magnifies: the crop is narrower than the screen.
        assertTrue(crop.width < w / 2)
    }

    @Test fun cropIsClampedToEveryScreenEdge() {
        val topLeft = BrowserLensCore.computeLensCropRect(LensRect(0, 0, 40, 20), w, h)!!
        assertEquals(0, topLeft.left)
        assertEquals(0, topLeft.top)
        assertTrue(topLeft.right <= w && topLeft.bottom <= h)
        val bottomRight = BrowserLensCore.computeLensCropRect(LensRect(w - 40, h - 20, w, h), w, h)!!
        assertEquals(w, bottomRight.right)
        assertEquals(h, bottomRight.bottom)
        assertTrue(bottomRight.left >= 0 && bottomRight.top >= 0)
        val offLeft = BrowserLensCore.computeLensCropRect(LensRect(-300, 800, 30, 880), w, h)!!
        assertTrue(offLeft.left >= 0 && offLeft.right <= w)
        assertTrue(offLeft.top >= 0 && offLeft.bottom <= h)
    }

    @Test fun noUsableFocusFallsBackToTheTopBand() {
        val band = BrowserLensCore.computeLensCropRect(null, w, h)!!
        assertEquals(LensRect(0, 0, w, (h * BrowserLensCore.DEFAULT_TOP_BAND).toInt()), band)
        // degenerate box
        assertEquals(band, BrowserLensCore.computeLensCropRect(LensRect(50, 50, 50, 90), w, h))
        // entirely outside the screen
        assertEquals(band, BrowserLensCore.computeLensCropRect(LensRect(-50, -90, -10, -20), w, h))
        assertEquals(band, BrowserLensCore.computeLensCropRect(LensRect(100, h + 10, 200, h + 50), w, h))
    }

    @Test fun zoomLimitsHoldForTinyAndHugeBoxes() {
        val tiny = BrowserLensCore.computeLensCropRect(LensRect(500, 900, 504, 904), w, h)!!
        val minCropW = (w / BrowserLensCore.MAX_ZOOM).toInt()
        assertTrue("tiny crop ${tiny.width} >= $minCropW", tiny.width >= minCropW - 1)
        val huge = BrowserLensCore.computeLensCropRect(LensRect(0, 0, w, h), w, h)!!
        assertTrue(huge.width <= w && huge.height <= h)
        assertTrue(huge.width >= w / 2)
        // invalid screen answers no crop
        assertNull(BrowserLensCore.computeLensCropRect(LensRect(10, 10, 50, 50), 0, h))
        assertNull(BrowserLensCore.computeLensCropRect(null, w, 0))
    }

    @Test fun theZoomParameterTightensTheCropAndIsClamped() {
        val f = LensRect(200, 700, 800, 900)
        val wide = BrowserLensCore.computeLensCropRect(f, w, h, zoom = 1.0f)!!
        val mid = BrowserLensCore.computeLensCropRect(f, w, h, zoom = BrowserLensCore.DEFAULT_ZOOM)!!
        val tight = BrowserLensCore.computeLensCropRect(f, w, h, zoom = 2.5f)!!
        assertTrue(wide.width > mid.width)
        assertTrue(mid.width > tight.width)
        // beyond MAX_ZOOM: same as MAX_ZOOM
        val atMax = BrowserLensCore.computeLensCropRect(f, w, h, zoom = BrowserLensCore.MAX_ZOOM)!!
        val past = BrowserLensCore.computeLensCropRect(f, w, h, zoom = 9f)!!
        assertEquals(atMax, past)
        // below MIN_ZOOM and NaN fall back to MIN_ZOOM / DEFAULT_ZOOM
        assertEquals(wide, BrowserLensCore.computeLensCropRect(f, w, h, zoom = 0.2f))
        assertEquals(mid, BrowserLensCore.computeLensCropRect(f, w, h, zoom = Float.NaN))
    }

    @Test fun passwordsSecureWindowsAndAuthOrCardPagesMask() {
        assertNull(BrowserLensCore.shouldMaskLens(page()))
        assertEquals(BrowserLensCore.REASON_PASSWORD, BrowserLensCore.shouldMaskLens(page(password = true)))
        assertEquals(BrowserLensCore.REASON_SECURE, BrowserLensCore.shouldMaskLens(page(secure = true)))
        assertEquals(BrowserLensCore.REASON_SENSITIVE_FIELD, BrowserLensCore.shouldMaskLens(page(focusSensitive = true)))
        for (url in listOf("https://accounts.example.com/v3/x", "https://example.com/login", "https://example.com/oauth/authorize",
            "https://example.com/users/sign_in", "https://example.com/2fa")) {
            assertEquals(url, BrowserLensCore.REASON_AUTH_URL, BrowserLensCore.shouldMaskLens(page(url = url)))
        }
        for (url in listOf("https://pay.example.com/step1", "https://checkout.example.com/cart", "https://example.com/payment/abc",
            "https://example.com/cards/add", "https://example.com/account/reset-password", "https://example.com/billing/history")) {
            assertEquals(url, BrowserLensCore.REASON_CARD_URL, BrowserLensCore.shouldMaskLens(page(url = url)))
        }
        // normal pages stay clear
        for (url in listOf("https://example.com/", "https://example.com/blog/login-design-tips", "https://example.com/?q=pay",
            "https://www.example.com/display/settings", "data:text/html,<p>hi")) {
            assertNull(url, BrowserLensCore.shouldMaskLens(page(url = url)))
        }
    }

    @Test fun domainAndTitleAreCleanAndCapped() {
        assertEquals("example.com", BrowserLensCore.domainOf("https://www.example.com/a/b?x=1"))
        assertEquals("", BrowserLensCore.domainOf("data:text/html,hi"))
        assertEquals("Hello world", BrowserLensCore.cleanTitle("  Hello\n  world ", masked = false, url = "https://example.com/"))
        assertEquals("x".repeat(BrowserLensCore.MAX_TITLE_CHARS), BrowserLensCore.cleanTitle("x".repeat(200), false, "https://example.com/"))
        // masked with an empty title shows only the domain
        assertEquals("bank.example", BrowserLensCore.cleanTitle("   ", masked = true, url = "https://www.bank.example/pay"))
        assertEquals("Card payment", BrowserLensCore.cleanTitle("Card payment", masked = true, url = "https://www.bank.example/pay"))
    }

    @Test fun disabledShowsNothing() {
        val off = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(page(), w, h, enabled = false, appInForeground = false))
        assertFalse(off.visible)
        assertFalse(off.enabled)
        assertEquals(BrowserLensCore.REASON_DISABLED, off.reason)
        assertNull(off.cropRect)
    }

    @Test fun backgroundShowsAndAppBotInFrontHidesThenShowsAgain() {
        val shown = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(page(), w, h, enabled = true, appInForeground = false))
        assertTrue(shown.visible)
        assertTrue(shown.enabled)
        assertEquals("Example Docs", shown.title)
        assertEquals("example.com", shown.domain)
        assertEquals(1, shown.tabId)
        assertNotNull(shown.cropRect)
        assertFalse(shown.masked)

        val inFront = BrowserLensCore.reduce(shown, LensEvent.AppForeground(true))
        assertFalse(inFront.visible)
        assertTrue(inFront.appInForeground)

        val back = BrowserLensCore.reduce(inFront, LensEvent.AppForeground(false))
        assertTrue(back.visible)
        assertFalse(back.appInForeground)

        // A page read while AppBot is in front never pops the lens.
        val quiet = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(page(), w, h, enabled = true, appInForeground = true))
        assertFalse(quiet.visible)
    }

    @Test fun swipeDismissesUntilTapAndANewPageResetsIt() {
        val shown = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(page(), w, h, enabled = true))
        val dismissed = BrowserLensCore.reduce(shown, LensEvent.SwipeDismiss)
        assertFalse(dismissed.visible)
        assertTrue(dismissed.dismissed)
        // backgrounding/foregrounding does not bring a dismissed lens back
        assertFalse(BrowserLensCore.reduce(BrowserLensCore.reduce(dismissed, LensEvent.AppForeground(true)), LensEvent.AppForeground(false)).visible)
        // the same page keeps the dismissal
        assertFalse(BrowserLensCore.reduce(dismissed, LensEvent.Page(page(), w, h, enabled = true)).visible)
        // tap reopens
        val reopened = BrowserLensCore.reduce(dismissed, LensEvent.TapOpen)
        assertTrue(reopened.visible)
        assertFalse(reopened.dismissed)
        // a new page also clears the dismissal
        val next = BrowserLensCore.reduce(dismissed, LensEvent.Page(page(url = "https://example.com/next"), w, h, enabled = true))
        assertTrue(next.visible)
        assertFalse(next.dismissed)
    }

    @Test fun aMaskedPageHasNoCropAndFallsBackToDomainInTheTitle() {
        val masked = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)),
            LensEvent.Page(page(url = "https://example.com/login", title = "Sign in", password = true), w, h, enabled = true))
        assertTrue(masked.visible)
        assertTrue(masked.masked)
        assertNull(masked.cropRect)
        assertEquals(BrowserLensCore.REASON_PASSWORD, masked.reason)
        assertEquals("Sign in", masked.title)
        // even a focus box on a masked page produces no crop
        val secure = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)),
            LensEvent.Page(page(title = "", secure = true), w, h, enabled = true))
        assertTrue(secure.masked)
        assertNull(secure.cropRect)
        assertEquals("example.com", secure.title)
        assertEquals(BrowserLensCore.REASON_SECURE, secure.reason)
    }

    @Test fun disablingAndClosingTheTabClearTheLens() {
        val shown = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(page(), w, h, enabled = true))
        val off = BrowserLensCore.reduce(shown, LensEvent.Disabled)
        assertFalse(off.visible)
        assertFalse(off.enabled)
        assertNull(off.cropRect)
        assertEquals(0, off.tabId)
        assertFalse(BrowserLensCore.reduce(off, LensEvent.AppForeground(false)).visible)

        val closed = BrowserLensCore.reduce(shown, LensEvent.TabClosed)
        assertFalse(closed.visible)
        assertEquals(BrowserLensCore.REASON_NO_TAB, closed.reason)
        assertEquals(0, closed.tabId)
        assertFalse(BrowserLensCore.reduce(closed, LensEvent.AppForeground(false)).visible)
    }

    @Test fun nothingIsDrawnWhenTheLivePageIsNotTheProbedOne() {
        val probed = "https://example.com/a"
        assertTrue(BrowserLensCore.mayDraw(probed, probed))
        assertFalse(BrowserLensCore.mayDraw(probed, "https://github.com/login/device"))
        assertFalse(BrowserLensCore.mayDraw(probed, "https://example.com/b"))
        assertFalse(BrowserLensCore.mayDraw(probed, null))
        assertFalse(BrowserLensCore.mayDraw("https://github.com/login", "https://github.com/login"))
        assertTrue(TabStatus.looksLikeLogin("https://github.com/login/device"))
        assertTrue(TabStatus.looksLikeLogin("https://accounts.google.com/"))
    }

    @Test fun theProbeAnswerIsParsedFromTheQuotedWebViewString() {
        val inner = """{"title":"Example Domain","url":"https://example.com/page?id=7","focus":[100,200,300,260],"focusSensitive":false,"hasPasswordField":false}"""
        val quoted = JSONObject.quote(inner)
        val p = BrowserLensCore.parseProbeAnswer(quoted, 3)!!
        assertEquals(3, p.tabId)
        assertEquals("Example Domain", p.title)
        assertEquals("https://example.com/page?id=7", p.url)
        assertEquals(LensRect(100, 200, 300, 260), p.focus)
        assertFalse(p.focusSensitive)
        assertFalse(p.hasPasswordField)

        val secret = BrowserLensCore.parseProbeAnswer(JSONObject.quote(
            """{"title":"x","url":"https://example.com/","focus":null,"focusSensitive":true,"hasPasswordField":true}"""), 1, secureWindow = true)!!
        assertNull(secret.focus)
        assertTrue(secret.focusSensitive)
        assertTrue(secret.hasPasswordField)
        assertTrue(secret.secureWindow)

        assertNull(BrowserLensCore.parseProbeAnswer(null, 1))
        assertNull(BrowserLensCore.parseProbeAnswer("null", 1))
        assertNull(BrowserLensCore.parseProbeAnswer("\"null\"", 1))
        assertNull(BrowserLensCore.parseProbeAnswer("\"not json\"", 1))
    }

    @Test fun theProbeScriptReadsTheFocusBoxAndSensitiveHints() {
        for (part in listOf("document.activeElement", "getBoundingClientRect", "autocomplete", "input[type=password]",
            "current-password", "one-time-code", "focusSensitive", "hasPasswordField", "document.title", "location.href",
            "focusLabel", "aria-label", "placeholder", "innerText"))
            assertTrue(part, part in BrowserLensCore.PROBE_SCRIPT)
    }

    @Test fun aFlatColourSampleIsBlankAndAChangedOneIsNot() {
        // The WebView draw bug leaves the whole crop at this one colour (RGB 14,14,18).
        val dark = 0xFF0E0E12.toInt()
        assertTrue(BrowserLensCore.isUniformSample(IntArray(64) { dark }))
        assertTrue(BrowserLensCore.isUniformSample(intArrayOf(dark)))
        // Empty samples carry no frame either.
        assertTrue(BrowserLensCore.isUniformSample(IntArray(0)))
        // Real page pixels vary.
        val varied = IntArray(64) { i -> if (i % 2 == 0) 0xFFFFFFFF.toInt() else 0xFF222222.toInt() }
        assertFalse(BrowserLensCore.isUniformSample(varied))
        // 99%+ of samples share one colour is still blank; 98% is not.
        val mostly = IntArray(100) { dark }
        mostly[7] = 0xFFFFFFFF.toInt()
        assertTrue(BrowserLensCore.isUniformSample(mostly))
        val twoOff = IntArray(100) { dark }
        twoOff[7] = 0xFFFFFFFF.toInt(); twoOff[42] = 0xFFFFFFFF.toInt()
        assertFalse(BrowserLensCore.isUniformSample(twoOff))
        // Small sets need every sample to match.
        assertFalse(BrowserLensCore.isUniformSample(intArrayOf(dark, dark, dark, 0xFFFFFFFF.toInt())))
    }

    @Test fun aBlankCropBitmapIsDetectedByItsSamples() {
        val page = intArrayOf(0xFFFFFFFF.toInt(), 0xFF336699.toInt(), 0xFFFFFFFF.toInt(), 0xFF336699.toInt())
        assertFalse(BrowserLensCore.isUniformBlankBitmap(320, 180, page))
        assertTrue(BrowserLensCore.isUniformBlankBitmap(320, 180, IntArray(16) { 0xFF0E0E12.toInt() }))
        // No pixels or no samples has nothing to show.
        assertTrue(BrowserLensCore.isUniformBlankBitmap(0, 180, page))
        assertTrue(BrowserLensCore.isUniformBlankBitmap(320, 0, page))
        assertTrue(BrowserLensCore.isUniformBlankBitmap(320, 180, IntArray(0)))
    }

    @Test fun aBlankCropFallsBackToATextPreviewOfFocusTitleAndDomain() {
        val labeled = page(title = "Example Domain", url = "https://example.com/", focusLabel = "  Learn\n  more  ")
        val shown = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(labeled, w, h, enabled = true))
        assertTrue(shown.visible)
        assertEquals("Learn more", shown.focusLabel)
        assertFalse(shown.cropBlank)
        // Blank draw reported: the lens stays up in text-preview mode.
        val blank = BrowserLensCore.reduce(shown, LensEvent.CropBlank(true))
        assertTrue(blank.cropBlank)
        assertTrue(blank.visible)
        assertEquals(listOf("Learn more", "example.com"), BrowserLensCore.fallbackLines(blank.title, blank.domain, blank.focusLabel))
        // No focus label: title first, then domain.
        assertEquals(listOf("Example Domain", "example.com"), BrowserLensCore.fallbackLines("Example Domain", "example.com", ""))
        // No title either: the domain still identifies the page.
        assertEquals(listOf("example.com"), BrowserLensCore.fallbackLines("", "example.com", ""))
        assertEquals(listOf("Hello", "example.com"), BrowserLensCore.fallbackLines("", "example.com", "Hello"))
        // A new page clears the blank state until its own crop is drawn.
        val next = BrowserLensCore.reduce(blank, LensEvent.Page(page(url = "https://example.com/next"), w, h, enabled = true))
        assertFalse(next.cropBlank)
        // Disabling and tab close clear the preview state too.
        val off = BrowserLensCore.reduce(blank, LensEvent.Disabled)
        assertFalse(off.cropBlank)
        assertEquals("", off.focusLabel)
        val closed = BrowserLensCore.reduce(blank, LensEvent.TabClosed)
        assertFalse(closed.cropBlank)
        assertEquals("", closed.focusLabel)
    }

    @Test fun aMaskedPageNeverKeepsTheFocusLabel() {
        val secret = page(title = "Sign in", url = "https://example.com/login", password = true, focusLabel = "card number")
        val masked = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(secret, w, h, enabled = true))
        assertTrue(masked.masked)
        assertEquals("", masked.focusLabel)
        assertNull(masked.cropRect)
    }

    @Test fun theProbeAnswerCarriesTheFocusLabel() {
        val inner = """{"title":"Example Domain","url":"https://example.com/","focus":[10,20,30,40],"focusSensitive":false,"hasPasswordField":false,"focusLabel":"Learn more"}"""
        val p = BrowserLensCore.parseProbeAnswer(JSONObject.quote(inner), 2)!!
        assertEquals("Learn more", p.focusLabel)
        // An older answer without the field keeps an empty label.
        val old = BrowserLensCore.parseProbeAnswer(JSONObject.quote("""{"title":"x","url":"https://example.com/"}"""), 1)!!
        assertEquals("", old.focusLabel)
    }

    @Test fun noActiveSlotHidesTheLensAndOneOrMoreActiveSlotsShowIt() {
        // Nothing is open (0 active slots): even a fresh page answer draws no card.
        val idle = BrowserLensCore.reduce(BrowserLensState(), LensEvent.Page(page(), w, h, enabled = true))
        assertFalse(idle.visible)
        // One or more active slots: the page of an active slot shows the card.
        val one = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Page(page(), w, h, enabled = true))
        assertTrue(one.visible)
        val two = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1, 2)),
            LensEvent.Page(page(), w, h, enabled = true))
        assertTrue(two.visible)
        // The last active slot goes idle (0 slots): the card clears itself at once.
        val done = BrowserLensCore.reduce(one, LensEvent.ActiveSlots(emptySet()))
        assertFalse(done.visible)
        assertEquals(0, done.tabId)
        assertTrue(done.activeSlots.isEmpty())
        assertEquals(BrowserLensCore.REASON_NO_ACTIVE_SLOT, done.reason)
        assertNull(done.cropRect)
        // A late page answer while 0 slots are active stays hidden (probe finishing after idle).
        val late = BrowserLensCore.reduce(done, LensEvent.Page(page(), w, h, enabled = true))
        assertFalse(late.visible)
        // A slot becomes active again: its page probe shows the card again.
        val again = BrowserLensCore.reduce(BrowserLensCore.reduce(late, LensEvent.ActiveSlots(setOf(1))),
            LensEvent.Page(page(), w, h, enabled = true))
        assertTrue(again.visible)
    }

    @Test fun anIdleSlotNeverKeepsShowingItsOldPageWhileAnotherSlotWorks() {
        // Slot 2 is showing its page while both slots are active.
        val shown2 = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1, 2)),
            LensEvent.Page(page(title = "Tab two", tabId = 2), w, h, enabled = true))
        assertTrue(shown2.visible)
        assertEquals(2, shown2.tabId)
        // Slot 2 goes idle while slot 1 is still active: slot 2's stale page is cleared, not kept on screen.
        val onlyOne = BrowserLensCore.reduce(shown2, LensEvent.ActiveSlots(setOf(1)))
        assertFalse(onlyOne.visible)
        assertEquals(0, onlyOne.tabId)
        assertEquals(setOf(1), onlyOne.activeSlots)
        assertEquals(BrowserLensCore.REASON_NO_ACTIVE_SLOT, onlyOne.reason)
        // A late probe answer from the now-idle slot 2 is ignored...
        val late2 = BrowserLensCore.reduce(onlyOne, LensEvent.Page(page(url = "https://example.com/old", tabId = 2), w, h, enabled = true))
        assertFalse(late2.visible)
        assertEquals(0, late2.tabId)
        // ...while slot 1's own page answer shows again.
        val slot1 = BrowserLensCore.reduce(late2, LensEvent.Page(page(url = "https://example.com/one", tabId = 1), w, h, enabled = true))
        assertTrue(slot1.visible)
        assertEquals(1, slot1.tabId)
    }

    @Test fun anOptedOutOwnerNeverSeesTheLensEvenWithActiveSlots() {
        val off = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1, 2)),
            LensEvent.Page(page(), w, h, enabled = false))
        assertFalse(off.visible)
        assertFalse(off.enabled)
        val slotsAgain = BrowserLensCore.reduce(off, LensEvent.ActiveSlots(setOf(1, 2)))
        assertFalse(slotsAgain.visible)
        assertFalse(slotsAgain.enabled)
        // Once disabled, a wake-up from active slots cannot bring the card back either.
        val disabled = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)), LensEvent.Disabled)
        assertTrue(disabled.activeSlots.isEmpty())
        assertFalse(BrowserLensCore.reduce(disabled, LensEvent.ActiveSlots(setOf(1))).visible)
    }

    @Test fun maskedAndDismissedStatesStillWinWhileSlotsAreActive() {
        val masked = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)),
            LensEvent.Page(page(url = "https://example.com/login", password = true), w, h, enabled = true))
        assertTrue(masked.masked)
        assertTrue(masked.visible)
        assertNull(masked.cropRect)
        val dismissed = BrowserLensCore.reduce(masked, LensEvent.SwipeDismiss)
        assertFalse(dismissed.visible)
        // Renewing the active slot does not override the owner's swipe dismissal.
        assertFalse(BrowserLensCore.reduce(dismissed, LensEvent.ActiveSlots(setOf(1))).visible)
        // The same page probed again keeps the dismissal while the work session continues.
        assertFalse(BrowserLensCore.reduce(dismissed, LensEvent.Page(page(url = "https://example.com/login", password = true), w, h, enabled = true)).visible)
    }

    @Test fun slotActivityKeepsTouchedSlotsActiveUntilTheIdleWindowPasses() {
        assertTrue(BrowserLensCore.SLOT_IDLE_MS > 0)
        val slots = LensSlotActivity(idleMs = 1_000)
        assertTrue(slots.active(0).isEmpty())
        assertNull(slots.nextExpiryMs(0))
        assertEquals(setOf(2), slots.touch(2, 100))
        assertEquals(setOf(1, 2), slots.touch(1, 200))
        assertEquals(setOf(1, 2), slots.active(1_099))
        assertEquals(1_100L, slots.nextExpiryMs(1_099))
        // Slot 2 idles out at 1_100; slot 1 (touched at 200) is still active.
        assertEquals(setOf(1), slots.active(1_100))
        assertEquals(1_200L, slots.nextExpiryMs(1_100))
        // Touching slot 2 again makes it active again after slot 1 has idled out.
        assertEquals(setOf(2), slots.touch(2, 1_800))
        assertEquals(setOf(2), slots.active(2_000))
        assertTrue(slots.active(2_800).isEmpty())
        // A long jump of the monotonic clock (device sleep) drops every stale slot.
        assertEquals(setOf(3), slots.touch(3, 3_000))
        assertTrue(slots.active(3_000 + 120_000).isEmpty())
        // Closing a slot stops it counting at once, before its idle window ends.
        assertTrue(slots.touch(4, 5_000) == setOf(4))
        assertTrue(slots.closed(4, 5_001).isEmpty())
        assertTrue(slots.active(5_002).isEmpty())
    }

    @Test fun aHiddenStateAlwaysRemovesTheCardWindow() {
        // Slots 1 and 2 active, the card shows slot 2's page: the window is drawn.
        val both = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1, 2)),
            LensEvent.Page(page(title = "Tab two", tabId = 2), w, h, enabled = true))
        assertTrue(both.visible)
        assertEquals(BrowserLensCore.OverlayAction.DRAW, BrowserLensCore.overlayAction(both))
        // Tab 2 closes while slot 1 stays active: the state clears at once, so the window must be
        // removed even though the later TabClosed step no longer sees tabId == 2.
        val afterSlotClose = BrowserLensCore.reduce(both, LensEvent.ActiveSlots(setOf(1)))
        assertFalse(afterSlotClose.visible)
        assertEquals(0, afterSlotClose.tabId)
        assertEquals(BrowserLensCore.OverlayAction.REMOVE, BrowserLensCore.overlayAction(afterSlotClose))
        val afterTabClosed = BrowserLensCore.reduce(afterSlotClose, LensEvent.TabClosed)
        assertEquals(BrowserLensCore.OverlayAction.REMOVE, BrowserLensCore.overlayAction(afterTabClosed))
        // Slot 2 going idle (30 s) while slot 1 stays active is the same path: remove the window too.
        val afterSlotIdle = BrowserLensCore.reduce(both, LensEvent.ActiveSlots(setOf(1)))
        assertEquals(BrowserLensCore.OverlayAction.REMOVE, BrowserLensCore.overlayAction(afterSlotIdle))
        // Every slot idle: remove.
        assertEquals(BrowserLensCore.OverlayAction.REMOVE,
            BrowserLensCore.overlayAction(BrowserLensCore.reduce(both, LensEvent.ActiveSlots(emptySet()))))
        // A still-visible state keeps the window.
        assertEquals(BrowserLensCore.OverlayAction.DRAW,
            BrowserLensCore.overlayAction(BrowserLensCore.reduce(both, LensEvent.ActiveSlots(setOf(1, 2, 3)))))
        // Masked, still visible while its slot is active: keep the window (the lock card is drawn).
        val masked = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)),
            LensEvent.Page(page(url = "https://example.com/login", password = true), w, h, enabled = true))
        assertEquals(BrowserLensCore.OverlayAction.DRAW, BrowserLensCore.overlayAction(masked))
    }

    @Test fun aSwipedAwayPageStaysHiddenAfterItsSlotGoesIdleAndIsProbedAgain() {
        val urlA = "https://example.com/docs"
        val shown = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(1)),
            LensEvent.Page(page(url = urlA), w, h, enabled = true))
        val swiped = BrowserLensCore.reduce(shown, LensEvent.SwipeDismiss)
        assertFalse(swiped.visible)
        assertEquals(urlA, swiped.dismissedUrl)
        // The slot goes idle (state cleared like a closed tab), then new work probes the same page again.
        val idle = BrowserLensCore.reduce(swiped, LensEvent.ActiveSlots(emptySet()))
        assertFalse(idle.visible)
        assertFalse(idle.dismissed)
        val sameAgain = BrowserLensCore.reduce(BrowserLensCore.reduce(idle, LensEvent.ActiveSlots(setOf(1))),
            LensEvent.Page(page(url = urlA), w, h, enabled = true))
        assertFalse(sameAgain.visible)
        assertTrue(sameAgain.dismissed)
        assertEquals(urlA, sameAgain.dismissedUrl)
        // A different page shows again and clears the remembered dismissal.
        val other = BrowserLensCore.reduce(sameAgain,
            LensEvent.Page(page(url = "https://example.com/other"), w, h, enabled = true))
        assertTrue(other.visible)
        assertFalse(other.dismissed)
        assertEquals("", other.dismissedUrl)
        // Back to the old page after that: it is just another new page and shows.
        val back = BrowserLensCore.reduce(other, LensEvent.Page(page(url = urlA), w, h, enabled = true))
        assertTrue(back.visible)
    }

    @Test fun aTapOpensTheSlotTheLensShows() {
        // Slot 1 is the SDK tab with its own full-screen browser; slots 2..9 are tabs of the home tab strip.
        assertEquals(BrowserLensCore.LensTapTarget.BROWSER_ACTIVITY, BrowserLensCore.tapTarget(0))
        assertEquals(BrowserLensCore.LensTapTarget.BROWSER_ACTIVITY, BrowserLensCore.tapTarget(1))
        assertEquals(BrowserLensCore.LensTapTarget.HOME_TAB, BrowserLensCore.tapTarget(2))
        assertEquals(BrowserLensCore.LensTapTarget.HOME_TAB, BrowserLensCore.tapTarget(9))
        // A masked sign-in tab keeps its slot (and still has no crop).
        val login = BrowserLensCore.reduce(BrowserLensState(activeSlots = setOf(2)), LensEvent.Page(
            page(url = "https://nid.naver.com/nidlogin.login", title = "NAVER", password = true, tabId = 2), w, h, enabled = true))
        assertTrue(login.masked)
        assertNull(login.cropRect)
        assertEquals(2, login.tabId)
        assertEquals(2, BrowserLensCore.tapSlot(login.tabId, 1))
        // No tab on the state: the slot it was last refreshed for; never an invalid slot.
        assertEquals(3, BrowserLensCore.tapSlot(0, 3))
        assertEquals(1, BrowserLensCore.tapSlot(0, 0))
        // The card carries the short tap hint, and the overlay stays secure and asks for the tab's slot.
        assertEquals("\uD0ED\uD558\uC5EC \uC5F4\uAE30", BrowserLensCore.TAP_HINT)
        val overlay = java.io.File("src/main/java/kr/kivilab/appbot/BrowserLensOverlay.kt").readText()
        assertTrue("FLAG_SECURE" in overlay)
        assertTrue("BrowserLensCore.TAP_HINT" in overlay)
        assertTrue("BrowserController.requestOpenSlot(" in overlay)
        assertTrue("setLaunchDisplayId(Display.DEFAULT_DISPLAY)" in overlay)
    }
}
