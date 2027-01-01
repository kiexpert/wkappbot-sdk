package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * The optional `slot` argument of the browser_* tools: omitted = 1 (the original SDK tab path), 2..9 = that
 * numbered tab only, and a numbered slot with no live page is refused with slot_not_open — never answered by slot 1.
 */
class BrowserSlotArgsTest {
    private fun refusal(block: () -> Unit): String = try {
        block()
        fail("expected a refusal")
        ""
    } catch (e: RuntimeException) {
        e.message ?: ""
    }

    private fun source(name: String) = File("src/main/java/kr/kivilab/appbot/$name").readText()

    @Test fun anOmittedSlotIsOneAndNeverAsksWhetherSlotOneIsOpen() {
        assertEquals(1, BrowserSlotArgs.parse(JSONObject()))
        val never = { _: Int -> throw AssertionError("slot 1 must not consult the live tab list") }
        assertEquals(1, BrowserSlotArgs.target(JSONObject(), creates = false, isOpen = never))
        assertEquals(1, BrowserSlotArgs.target(JSONObject().put("slot", 1), creates = false, isOpen = never))
        println("PASS anOmittedSlotIsOneAndNeverAsksWhetherSlotOneIsOpen")
    }

    @Test fun everySlotFromOneToNineIsAccepted() {
        for (n in 1..9) {
            assertEquals(n, BrowserSlotArgs.parse(JSONObject().put("slot", n)))
            assertEquals(n.toLong(), BrowserSlotArgs.parse(JSONObject().put("slot", n.toLong())).toLong())
        }
        println("PASS everySlotFromOneToNineIsAccepted")
    }

    @Test fun slotMustBeAJsonIntegerFromOneToNine() {
        val bad: List<Any> = listOf(0, -1, 10, 42, 2.0, 2.5, "2", "abc", true, JSONObject.NULL, JSONObject(),
            Long.MAX_VALUE, Long.MIN_VALUE)
        for (v in bad) {
            val msg = refusal { BrowserSlotArgs.parse(JSONObject().put("slot", v)) }
            assertEquals("slot=$v", BrowserSlotArgs.BAD, msg)
        }
        println("PASS slotMustBeAJsonIntegerFromOneToNine")
    }

    @Test fun aNumberedSlotWithNoOpenTabIsRefusedWithSlotNotOpen() {
        for (slot in 2..9) {
            val msg = refusal { BrowserSlotArgs.target(JSONObject().put("slot", slot)) { false } }
            assertTrue(msg, msg.startsWith("slot_not_open"))
            assertTrue(msg, msg.contains("no browser tab in slot $slot"))
            assertTrue(msg, msg.contains("browser_open"))
        }
        // No live-tab answer at all is a refusal too (fail closed), never an assumption that something is open.
        assertTrue(refusal { BrowserSlotArgs.target(JSONObject().put("slot", 2)) }.startsWith("slot_not_open"))
        println("PASS aNumberedSlotWithNoOpenTabIsRefusedWithSlotNotOpen")
    }

    @Test fun aMissingSlotIsNeverAnsweredBySlotOne() {
        val asked = ArrayList<Int>()
        // Only slot 1 is alive: a call naming slot 2 is refused, and the tab list is only ever asked about slot 2.
        val msg = refusal { BrowserSlotArgs.target(JSONObject().put("slot", 2)) { asked.add(it); it == 1 } }
        assertTrue(msg.startsWith("slot_not_open"))
        assertEquals(listOf(2), asked)
        // The same for another numbered slot: slot 2 being alive does not answer slot 3.
        val asked3 = ArrayList<Int>()
        val msg3 = refusal { BrowserSlotArgs.target(JSONObject().put("slot", 3)) { asked3.add(it); it == 2 } }
        assertTrue(msg3.startsWith("slot_not_open"))
        assertEquals(listOf(3), asked3)
        println("PASS aMissingSlotIsNeverAnsweredBySlotOne")
    }

    @Test fun anOpenNumberedSlotTargetsExactlyThatSlot() {
        for (slot in 2..9) {
            val asked = ArrayList<Int>()
            assertEquals(slot, BrowserSlotArgs.target(JSONObject().put("slot", slot)) { asked.add(it); it == slot })
            assertEquals(listOf(slot), asked)
        }
        println("PASS anOpenNumberedSlotTargetsExactlyThatSlot")
    }

    @Test fun browserOpenMayTargetANumberedSlotThatIsNotOpenYet() {
        val never = { _: Int -> throw AssertionError("browser_open may create the slot") }
        assertEquals(2, BrowserSlotArgs.target(JSONObject().put("slot", 2), creates = true, isOpen = never))
        assertEquals(9, BrowserSlotArgs.target(JSONObject().put("slot", 9), creates = true, isOpen = never))
        // An out-of-range slot is still refused even for browser_open.
        assertEquals(BrowserSlotArgs.BAD, refusal { BrowserSlotArgs.target(JSONObject().put("slot", 10), creates = true) })
        println("PASS browserOpenMayTargetANumberedSlotThatIsNotOpenYet")
    }

    @Test fun everyBrowserToolAdvertisesTheOptionalSlotAndKeepsItsOwnArguments() {
        val expected = setOf("browser_open", "browser_snapshot", "browser_eval", "browser_screenshot", "browser_find",
            "browser_act", "browser_fill_form", "browser_type", "browser_click", "browser_need_human")
        assertEquals(expected, BrowserTools.NAMES)
        for ((name, _, props) in BrowserTools.TOOLS) {
            val slot = props.optJSONObject("slot")
            assertNotNull("$name advertises slot", slot)
            assertEquals("$name slot type", "integer", slot!!.getString("type"))
            assertEquals("$name slot minimum", 1, slot.getInt("minimum"))
            assertEquals("$name slot maximum", 9, slot.getInt("maximum"))
            assertTrue("$name slot default", slot.getString("description").contains("default 1"))
            assertFalse("$name keeps slot optional", props.has("required"))
        }
        fun props(name: String) = BrowserTools.TOOLS.first { it.first == name }.third
        assertTrue(props("browser_open").has("url"))
        assertTrue(props("browser_eval").has("js"))
        assertTrue(props("browser_snapshot").has("delta"))
        assertTrue(props("browser_find").has("query"))
        assertTrue(props("browser_act").has("op"))
        assertTrue(props("browser_act").has("timeoutMs"))
        assertTrue(props("browser_fill_form").has("fields"))
        assertTrue(props("browser_type").has("selector") && props("browser_type").has("text"))
        assertTrue(props("browser_click").has("selector"))
        assertTrue(props("browser_need_human").has("reason") && props("browser_need_human").has("touchToTakeover"))
        println("PASS everyBrowserToolAdvertisesTheOptionalSlotAndKeepsItsOwnArguments")
    }

    /** Slot 1 (omitted) calls the exact original tool bodies: no slot argument is passed, behaviour is unchanged. */
    @Test fun slotOneKeepsTheOriginalToolBodies() {
        val tools = source("BrowserTools.kt")
        val at = tools.indexOf("fun call(")
        val end = tools.indexOf("fun cli(", at)
        assertTrue(at >= 0 && end > at)
        val call = tools.substring(at, end)
        for (line in listOf(
            "\"browser_open\" -> b.open(ctx, a.optString(\"url\"), controlReturn, openMode(a))",
            "\"browser_eval\" -> b.eval(ctx, a.optString(\"js\"))",
            "\"browser_screenshot\" -> b.guardedScreenshot(ctx)",
            "\"browser_snapshot\" -> snapshot(ctx, a)",
            "\"browser_find\" -> find(ctx, a)",
            "\"browser_act\" -> act(ctx, a)",
            "\"browser_fill_form\" -> fillForm(ctx, a)",
            "\"browser_type\" -> b.type(ctx, a.optString(\"selector\"), a.optString(\"text\"))",
            "\"browser_click\" -> b.click(ctx, a.optString(\"selector\"))",
            "\"reason\", \"login / captcha / SMS code\"), a.optBoolean(\"touchToTakeover\", false))")) {
            assertTrue("slot 1 branch keeps: $line", call.contains(line))
        }
        assertTrue("slot 1 branch is chosen only for the default slot",
            tools.contains("val slot = BrowserSlotArgs.target(a, creates = name == \"browser_open\") { b.slotOpen(it) }"))
        assertTrue(tools.contains("else slotted(ctx, name, a, slot, controlReturn)"))
        println("PASS slotOneKeepsTheOriginalToolBodies")
    }

    /** A call that names slot 2..9 forwards that slot to the tool body: one branch per browser_* tool. */
    @Test fun everySlottedToolCarriesItsSlotAndNeverFallsBack() {
        val tools = source("BrowserTools.kt")
        val start = tools.indexOf("private fun slotted(")
        val end = tools.indexOf("fun call(", start)
        assertTrue(start >= 0 && end > start)
        val slotted = tools.substring(start, end)
        for (line in listOf(
            "if (name == \"browser_open\") return b.openSlot(ctx, a.optString(\"url\"), slot, controlReturn, openMode(a))",
            "BrowserSlotArgs.requireOpen(slot) { b.slotOpen(it) }",
            "\"browser_eval\" -> b.eval(ctx, a.optString(\"js\"), slot)",
            "\"browser_screenshot\" -> b.guardedScreenshot(ctx, slot)",
            "\"browser_snapshot\" -> snapshot(ctx, a, slot)",
            "\"browser_find\" -> find(ctx, a, slot)",
            "\"browser_act\" -> act(ctx, a, slot)",
            "\"browser_fill_form\" -> fillForm(ctx, a, slot)",
            "\"browser_type\" -> b.type(ctx, a.optString(\"selector\"), a.optString(\"text\"), slot)",
            "\"browser_click\" -> b.click(ctx, a.optString(\"selector\"), slot)",
            "\"reason\", \"login / captcha / SMS code\"), a.optBoolean(\"touchToTakeover\", false), slot)")) {
            assertTrue("slotted dispatch has: $line", slotted.contains(line))
        }
        // Inside the slotted path nothing may call the slot-1 default body: no bare eval/click/type/screenshot call.
        for (bare in listOf("b.eval(ctx, a.optString(\"js\"))", "b.guardedScreenshot(ctx)", "b.click(ctx, a.optString(\"selector\"))",
            "b.type(ctx, a.optString(\"selector\"), a.optString(\"text\"))", "snapshot(ctx, a)", "find(ctx, a)", "act(ctx, a)", "fillForm(ctx, a)")) {
            assertFalse("slotted path must pass slot to $bare", slotted.contains(bare))
        }
        // The slot_not_open refusal is reported with its code so a caller can tell it from a page error.
        assertTrue(tools.contains("if (error.startsWith(BrowserSlotArgs.NOT_OPEN)) it.put(\"code\", BrowserSlotArgs.NOT_OPEN)"))
        println("PASS everySlottedToolCarriesItsSlotAndNeverFallsBack")
    }

    /** Helpers that wait for a load and settle run on the requested slot's page, not slot 1. */
    @Test fun theSettlingAndSnapshotHelpersThreadTheirSlot() {
        val tools = source("BrowserTools.kt")
        for (line in listOf(
            "BrowserController.eval(ctx, wrapped(\"window.__wkSettle\", opts, script(ctx, \"settle.js\")), slot)",
            "BrowserController.afterAction(ctx, slot, seqBefore = seq, graceMs = graceMs)",
            "BrowserController.afterAction(ctx, slot, seqBefore = seq, graceMs = 0)",
            "BrowserController.waitIdle(ctx, slot)",
            "BrowserController.navSeq(ctx, slot)",
            "combined(script(ctx, \"dom.js\"), script(ctx, \"snapshot.js\"))), slot)",
            "combined(script(ctx, \"dom.js\"), script(ctx, \"find.js\"))), slot)")) {
            assertTrue("slot is threaded: $line", tools.contains(line))
        }
        println("PASS theSettlingAndSnapshotHelpersThreadTheirSlot")
    }

    /** The screenshot guard (password / one-time code / card probe) and the shot itself read the named slot's page. */
    @Test fun theScreenshotGuardAndTheShotUseTheRequestedSlot() {
        val controller = source("BrowserController.kt")
        assertTrue(controller.contains("fun guardedScreenshot(ctx: Context, slot: Int = 1): String"))
        assertTrue(controller.contains("evalRaw(ctx, SensitivePage.PROBE, 5_000, slot)"))
        assertTrue(controller.contains("return screenshot(ctx, slot)"))
        println("PASS theScreenshotGuardAndTheShotUseTheRequestedSlot")
    }

    /** browser_open on slot 2..9 opens or reuses that numbered tab; need_human shows that tab, not slot 1. */
    @Test fun numberedSlotOpenAndNeedHumanTargetThatSlot() {
        val controller = source("BrowserController.kt")
        assertTrue(controller.contains("fun openSlot(ctx: Context, url: String, slot: Int, controlReturn: ((Int) -> Unit)? = null, mode: BrowserMode? = null): JSONObject"))
        assertTrue(controller.contains("if (slot == 1) return open(ctx, url, controlReturn, mode)"))
        assertTrue(controller.contains("val checked = BrowserOpenRoute.checkedUrl(url) ?: error(\"url must be http(s) or data:text/html\")"))
        assertTrue(controller.contains("return BrowserSlotArgs.upgradedFrom(checked, openCdp(ctx, BrowserOpenRoute(checked, slot, mode), controlReturn))"))
        assertTrue(controller.contains("fun slotOpen(slot: Int): Boolean = onMain"))
        // A numbered slot that closed between the tool's check and the WebView lookup still answers slot_not_open;
        // a page process that died keeps its own PAGE_DIED message on every slot (cdp eval --tab N checks it).
        assertTrue(controller.contains("check(slot !in gone) { PAGE_DIED }"))
        assertTrue(controller.contains("else extra[slot]?.let { it.view to it.owner } ?: error(BrowserSlotArgs.notOpen(slot))"))
        val needHuman = controller.substring(controller.indexOf("fun needHuman("), controller.indexOf("const val EXTRA_SLOT"))
        assertTrue(needHuman.contains("extra[slot]?.takeIf { slot !in gone } ?: error(BrowserSlotArgs.notOpen(slot))"))
        assertTrue(needHuman.contains("openSlotRequest.value = slot"))
        assertTrue(needHuman.contains("if (openSlotRequest.value == slot) openSlotRequest.value = null"))
        assertTrue(needHuman.contains("Intent(ctx, MainActivity::class.java)"))
        assertTrue(needHuman.contains(".putExtra(EXTRA_SLOT, slot)"))
        // The intent extra is consumed once, so a rotation/recreate does not force Home again.
        assertTrue(source("MainActivity.kt").contains("intent.removeExtra(BrowserController.EXTRA_SLOT)"))
        println("PASS numberedSlotOpenAndNeedHumanTargetThatSlot")
    }

    /** The URL rule shared by cdp open and browser_open on slot 2..9: http(s) or data:text/html, no credentials. */
    @Test fun theNumberedSlotUrlRuleIsTheCdpOpenRule() {
        assertNotNull(BrowserOpenRoute.checkedUrl("https://example.com/a?b=1#c"))
        assertNotNull(BrowserOpenRoute.checkedUrl("http://example.com/"))
        assertNotNull(BrowserOpenRoute.checkedUrl("data:text/html,%3Ctitle%3Ex%3C/title%3E"))
        for (bad in listOf("", "file:///x", "content://x/y", "javascript:alert(1)", "intent://x#Intent;end",
            "https://u@a.test/", "https://u:pw@a.test/", "https://a.test/x y", "https://", "https://a.test/\n",
            "https://a.test/" + "a".repeat(4100))) {
            assertNull("checkedUrl(${bad.take(30)})", BrowserOpenRoute.checkedUrl(bad))
            assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", bad)))
        }
        println("PASS theNumberedSlotUrlRuleIsTheCdpOpenRule")
    }

    /** Snapshot refs and delta state live in each page's own window, so one slot cannot read or move another's refs. */
    @Test fun snapshotRefsAndDeltaStateLiveInEachPagesOwnWindow() {
        val dom = File("src/main/assets/browser/dom.js").readText(Charsets.UTF_8)
        val snapshot = File("src/main/assets/browser/snapshot.js").readText(Charsets.UTF_8)
        assertTrue(dom.contains("window.__wkSnap || (window.__wkSnap =") && dom.contains("window.__wkDom"))
        assertTrue(snapshot.contains("window.__wkSnapOpts"))
        // BrowserTools holds only the page scripts: no ref table shared between slots.
        val tools = source("BrowserTools.kt")
        assertTrue(tools.contains("private val scripts = ConcurrentHashMap<String, String>()"))
        println("PASS snapshotRefsAndDeltaStateLiveInEachPagesOwnWindow")
    }

    /** Regression: a numbered slot open carries the same optional mode as slot 1, and a bad mode is refused. */
    @Test fun aNumberedSlotOpenCarriesTheModeOptionLikeSlotOne() {
        val mobile = JSONObject().put("url", "https://a.test/").put("slot", 2).put("mode", "mobile")
        assertEquals(BrowserMode.MOBILE, BrowserTools.openMode(mobile))
        assertEquals(BrowserMode.DESKTOP, BrowserTools.openMode(JSONObject().put("slot", 9).put("mode", "desktop")))
        assertNull("mode omitted keeps the tab's mode", BrowserTools.openMode(JSONObject().put("slot", 2)))
        for (bad in listOf<Any>("tablet", "", true, 2)) {
            val msg = refusal { BrowserTools.openMode(JSONObject().put("slot", 2).put("mode", bad)) }
            assertTrue("mode=$bad -> $msg", msg.contains("mode must be desktop or mobile"))
        }
        // The mode travels with the slot into the route openCdp gets (never dropped on the way).
        val route = BrowserOpenRoute("https://a.test/", 2, BrowserMode.MOBILE)
        assertEquals(2, route.slot)
        assertEquals(BrowserMode.MOBILE, route.mode)
        val tools = source("BrowserTools.kt")
        assertTrue(tools.contains("if (name == \"browser_open\") return b.openSlot(ctx, a.optString(\"url\"), slot, controlReturn, openMode(a))"))
        val controller = source("BrowserController.kt")
        assertTrue(controller.contains("openCdp(ctx, BrowserOpenRoute(checked, slot, mode), controlReturn)"))
        println("PASS aNumberedSlotOpenCarriesTheModeOptionLikeSlotOne")
    }

    /** Regression: main's cdp open parse keeps --mode and any option order (never the old fixed 3..5 arg shape). */
    @Test fun cdpOpenParseKeepsModeAndAnyOptionOrder() {
        val u = "https://example.com/a"
        val r1 = BrowserOpenRoute.parse(listOf("cdp", "open", u, "--tab", "2", "--mode", "mobile"))!!
        val r2 = BrowserOpenRoute.parse(listOf("cdp", "open", u, "--mode", "mobile", "--tab", "2"))!!
        assertEquals(2, r1.slot); assertEquals(BrowserMode.MOBILE, r1.mode)
        assertEquals(2, r2.slot); assertEquals(BrowserMode.MOBILE, r2.mode)
        val r3 = BrowserOpenRoute.parse(listOf("cdp", "open", u, "--mode", "desktop"))!!
        assertEquals(1, r3.slot); assertEquals(BrowserMode.DESKTOP, r3.mode)
        val r4 = BrowserOpenRoute.parse(listOf("cdp", "open", u, "--new-tab", "--mode", "mobile"))!!
        assertEquals(0, r4.slot); assertEquals(BrowserMode.MOBILE, r4.mode)
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", u, "--tab", "2", "--mode", "tablet")))
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", u, "--mode", "mobile", "--mode", "desktop")))
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", u, "--tab", "2", "--tab", "3")))
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", u, "--unknown")))
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open")))
        println("PASS cdpOpenParseKeepsModeAndAnyOptionOrder")
    }

    /** Regression: browser_open answers an http -> https upgrade as upgradedFrom on every slot (openCdp says upgradedTo). */
    @Test fun browserOpenAnswersUpgradedFromOnEverySlot() {
        val upgraded = JSONObject().put("tabId", "web-2").put("slot", 2).put("created", true).put("upgradedTo", "https://a.test/")
        val mapped = BrowserSlotArgs.upgradedFrom("http://a.test/", upgraded)
        assertEquals("http://a.test/", mapped.getString("upgradedFrom"))
        assertFalse("the openCdp-only name is not left beside it", mapped.has("upgradedTo"))
        assertEquals("web-2", mapped.getString("tabId")); assertEquals(2, mapped.getInt("slot"))
        val plain = JSONObject().put("slot", 2).put("title", "t")
        val same = BrowserSlotArgs.upgradedFrom("https://a.test/", plain)
        assertFalse("no upgrade, no upgradedFrom", same.has("upgradedFrom"))
        assertEquals("t", same.getString("title"))
        // Slot 1's open() already answers upgradedFrom; openSlot maps the numbered-slot answer to the same key.
        val controller = source("BrowserController.kt")
        assertTrue(controller.contains("if (target != url) r.put(\"upgradedFrom\", url)"))
        assertTrue(controller.contains("return BrowserSlotArgs.upgradedFrom(checked, openCdp(ctx, BrowserOpenRoute(checked, slot, mode), controlReturn))"))
        println("PASS browserOpenAnswersUpgradedFromOnEverySlot")
    }
}
